use core::cell::Cell;

use embassy_sync::{
    blocking_mutex::{Mutex as BlockingMutex, raw::RawMutex},
    mutex::Mutex,
    signal::Signal,
};

use crate::transfer::{Fault, Reply, Request};

// One SD worker, one bounded reply buffer, two independently cancellable transports.
pub(super) struct Downloads<M: RawMutex> {
    ready: BlockingMutex<M, Cell<bool>>,
    outstanding: Mutex<M, bool>,
    input: Signal<M, Request>,
    output: Signal<M, Reply>,
}

impl<M: RawMutex> Downloads<M> {
    pub(super) const fn new() -> Self {
        Self {
            ready: BlockingMutex::new(Cell::new(false)),
            outstanding: Mutex::new(false),
            input: Signal::new(),
            output: Signal::new(),
        }
    }

    pub(super) fn start(&self) {
        self.ready.lock(|ready| ready.set(true));
    }

    pub(super) fn stop(&self) {
        self.ready.lock(|ready| {
            ready.set(false);
            // A request already taken by the worker is completed by that worker.
            if self.input.try_take().is_some() {
                self.finish(Reply::Error(Fault::Unavailable));
            }
        });
    }

    // Admission is atomic with stop(), including for GNSS queue writes.
    pub(super) fn when_ready(&self, admit: impl FnOnce() -> bool) -> bool {
        self.ready.lock(|ready| ready.get() && admit())
    }

    pub(super) async fn request(&self, request: Request) -> Reply {
        let mut outstanding = self.outstanding.lock().await;
        if *outstanding {
            // Another client disconnected after submitting. Consume only its reply,
            // even if this drain is itself cancelled. No new request can overtake it.
            self.output.wait().await;
            *outstanding = false;
        }
        if !self.when_ready(|| {
            self.input.signal(request);
            true
        }) {
            return Reply::Error(Fault::Unavailable);
        }
        *outstanding = true;
        let reply = self.output.wait().await;
        *outstanding = false;
        reply
    }

    pub(super) async fn next(&self) -> Request {
        self.input.wait().await
    }

    pub(super) fn finish(&self, reply: Reply) {
        self.output.signal(reply);
    }
}

#[cfg(test)]
mod tests {
    use core::{
        pin::Pin,
        task::{Context, Poll, Waker},
    };

    use embassy_sync::blocking_mutex::raw::NoopRawMutex;

    use super::*;
    use crate::transfer::SegmentName;

    fn poll<F: Future>(future: Pin<&mut F>) -> Poll<F::Output> {
        future.poll(&mut Context::from_waker(Waker::noop()))
    }

    #[test]
    fn cancelled_clients_neither_replace_sd_work_nor_receive_another_clients_reply() {
        let downloads = Downloads::<NoopRawMutex>::new();
        downloads.start();
        let list = Request::List { after: None };
        let read = Request::Read {
            name: SegmentName::parse(b"20240229T235959Z.UBX").unwrap(),
            offset: 0,
            len: 100,
        };
        let mut first = Box::pin(downloads.request(read));
        let mut second = Box::pin(downloads.request(list));
        assert!(poll(first.as_mut()).is_pending());
        assert!(poll(second.as_mut()).is_pending());
        assert_eq!(poll(Box::pin(downloads.next()).as_mut()), Poll::Ready(read));
        drop(first);
        assert!(poll(second.as_mut()).is_pending());
        // A second disconnect while draining does not consume the right to the reply.
        drop(second);
        let mut third = Box::pin(downloads.request(list));
        assert!(poll(third.as_mut()).is_pending());
        assert!(poll(Box::pin(downloads.next()).as_mut()).is_pending());
        downloads.finish(Reply::Error(Fault::NotFound));
        assert!(poll(third.as_mut()).is_pending());
        assert_eq!(poll(Box::pin(downloads.next()).as_mut()), Poll::Ready(list));
        downloads.finish(Reply::End);
        assert!(matches!(poll(third.as_mut()), Poll::Ready(Reply::End)));
        assert!(poll(Box::pin(downloads.next()).as_mut()).is_pending());
    }

    #[test]
    fn stopping_the_card_completes_a_queued_request_and_closes_admission() {
        let downloads = Downloads::<NoopRawMutex>::new();
        let list = Request::List { after: None };
        downloads.start();
        let mut queued = Box::pin(downloads.request(list));
        assert!(poll(queued.as_mut()).is_pending());
        downloads.stop();
        assert!(matches!(
            poll(queued.as_mut()),
            Poll::Ready(Reply::Error(Fault::Unavailable))
        ));
        assert!(matches!(
            poll(Box::pin(downloads.request(list)).as_mut()),
            Poll::Ready(Reply::Error(Fault::Unavailable))
        ));
        assert!(poll(Box::pin(downloads.next()).as_mut()).is_pending());
    }
}
