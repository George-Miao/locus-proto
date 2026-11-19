use core::cell::Cell;

use embassy_sync::{blocking_mutex::raw::NoopRawMutex, signal::Signal};
use heapless::String;
use trouble_host::{
    att::{AttClient, AttReq},
    prelude::*,
};

use super::StatusService;
use crate::{
    storage,
    transfer::{Decoder, Fault, Reply as LogReply, Request},
};

type Link<'a, 'b> = GattConnection<'a, 'b, DefaultPacketPool>;

// All state belongs to one connection. Only a completed, acknowledged command
// reaches the SD task. Event handling and status updates continue during reads.
pub(super) struct Stream {
    requests: Signal<NoopRawMutex, Result<Request, Fault>>,
    busy: Cell<bool>,
}

impl Stream {
    pub(super) fn new() -> Self {
        Self {
            requests: Signal::new(),
            busy: Cell::new(false),
        }
    }

    pub(super) fn busy(&self) -> bool {
        self.busy.get()
    }

    pub(super) async fn write(
        &self,
        write: WriteEvent<'_, '_, DefaultPacketPool>,
        decoder: &mut Decoder,
        service: &StatusService,
        link: &Link<'_, '_>,
    ) -> Result<(), Error> {
        let AttClient::Request(AttReq::Write { data, .. }) = write.payload().incoming() else {
            // Write Commands have no ATT response. Do not execute or buffer one.
            write.accept_unprocessed()?.send().await;
            return Ok(());
        };
        let error = if let Err(error) = access(service, link) {
            Some(error)
        } else if self.busy() {
            Some(AttErrorCode::PROCEDURE_ALREADY_IN_PROGRESS)
        } else if data.len() > payload_limit(link)? {
            Some(AttErrorCode::INVALID_ATTRIBUTE_VALUE_LENGTH)
        } else {
            None
        };
        if let Some(error) = error {
            write.reject(error)?.send().await;
            return Ok(());
        }
        let command = decoder.log_fragment(data);
        // The attribute is a stream endpoint, not a cached value.
        write.accept_unprocessed()?.send().await;
        if let Some(command) = command {
            self.busy.set(true);
            self.requests.signal(command);
        }
        Ok(())
    }

    pub(super) async fn send(
        &self,
        service: &StatusService,
        link: &Link<'_, '_>,
    ) -> Result<(), Error> {
        loop {
            let command = self.requests.wait().await;
            access(service, link)?;
            let reply = match command {
                Ok(request) => storage::request(request).await,
                Err(fault) => LogReply::Error(fault),
            };
            let mut line = String::<48>::new();
            reply
                .write_header(&mut line)
                .expect("bounded log reply header");
            for mut bytes in [line.as_bytes(), reply.data()] {
                while !bytes.is_empty() {
                    access(service, link)?;
                    let (fragment, tail) = bytes.split_at(bytes.len().min(payload_limit(link)?));
                    // Never store raw GNSS bytes in the server's attribute table.
                    service.reply.notify_raw(link, fragment, false).await?;
                    bytes = tail;
                }
            }
            self.busy.set(false);
        }
    }
}

fn access(service: &StatusService, link: &Link<'_, '_>) -> Result<(), AttErrorCode> {
    if link.raw().security_level() != Ok(SecurityLevel::EncryptedAuthenticated) {
        return Err(AttErrorCode::INSUFFICIENT_AUTHENTICATION);
    }
    if !service.reply.should_notify(link) {
        return Err(AttErrorCode::CCCD_IMPROPERLY_CONFIGURED);
    }
    Ok(())
}

fn payload_limit(link: &Link<'_, '_>) -> Result<usize, Error> {
    let mtu = link.raw().att_mtu();
    if mtu < 23 {
        return Err(Error::InvalidValue);
    }
    Ok(usize::from(mtu - 3))
}
