use embassy_usb::{
    class::cdc_acm::{CdcAcmClass, Receiver, Sender},
    driver::EndpointError,
};
use heapless::String;

use super::{Open, OpenReceiver, PACKET_SIZE, UsbDriver, send_line, while_open};
use crate::{
    status, storage,
    transfer::{Command, Decoder, Reply, StatusRequest},
};

static OPEN: Open = Open::new_with(false);

pub(super) fn set_open(open: bool) {
    // The USB control handler is the only writer.
    if OPEN.try_get() != Some(open) {
        OPEN.sender().send(open);
    }
}

pub(super) async fn run<'d>(class: CdcAcmClass<'d, UsbDriver<'d>>) {
    let (mut sender, mut receiver) = class.split();
    let mut open = OPEN.receiver().expect("one download task");
    loop {
        open.get_and(|open| *open).await;
        serve(&mut open, &mut sender, &mut receiver).await;
    }
}

async fn serve<'d>(
    open: &mut OpenReceiver<'_>,
    sender: &mut Sender<'d, UsbDriver<'d>>,
    receiver: &mut Receiver<'d, UsbDriver<'d>>,
) {
    let mut decoder = Decoder::default();
    let mut packet = [0; PACKET_SIZE];
    loop {
        let Some(n) = while_open(open, receiver.read_packet(&mut packet)).await else {
            return;
        };
        for &byte in &packet[..n] {
            let Some(command) = decoder.push(byte) else {
                continue;
            };
            let reply = match command {
                Ok(Command::Status(request)) => {
                    if while_open(open, send_status(sender, request)).await.is_none() {
                        return;
                    }
                    continue;
                }
                Ok(Command::Storage(request)) => {
                    let Some(reply) =
                        while_open(open, async { Ok(storage::request(request).await) }).await
                    else {
                        return;
                    };
                    reply
                }
                Err(fault) => Reply::Error(fault),
            };
            if while_open(open, respond(sender, &reply)).await.is_none() {
                return;
            }
        }
    }
}

async fn send_status<'d>(
    sender: &mut Sender<'d, UsbDriver<'d>>,
    request: StatusRequest,
) -> Result<(), EndpointError> {
    if request == StatusRequest::Basic {
        let info = status::packet();
        sender.write_packet(b"STATUS 20\n").await?;
        return sender.write_packet(&info).await;
    }
    let (info, fix) = status::packets();
    let errors = status::errors::packet();
    let capacity = (request == StatusRequest::Capacity).then(status::capacity_packet);
    let header = if capacity.is_some() { b"STATUS 57\n" } else { b"STATUS 48\n" };
    sender.write_packet(header).await?;
    sender.write_packet(&info).await?;
    sender.write_packet(&fix).await?;
    sender.write_packet(&errors).await?;
    if let Some(capacity) = capacity {
        sender.write_packet(&capacity).await?;
    }
    Ok(())
}

async fn respond<'d>(
    sender: &mut Sender<'d, UsbDriver<'d>>,
    reply: &Reply,
) -> Result<(), EndpointError> {
    let mut line = String::<48>::new();
    reply
        .write_header(&mut line)
        .expect("the segment header fits in one USB packet");
    sender.write_packet(line.as_bytes()).await?;
    if !reply.data().is_empty() {
        send_line(sender, reply.data()).await?;
    }
    Ok(())
}
