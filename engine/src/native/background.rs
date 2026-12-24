//! The Linux frontends need to return to the compositor while a long
//! spelling is being decoded. Only immutable model inputs go to this worker.
use std::{
    io,
    os::{fd::AsRawFd, unix::net::UnixDatagram},
    panic::{catch_unwind, AssertUnwindSafe},
    sync::{mpsc, Arc, Mutex, Weak},
    thread,
};

type Work = Box<dyn FnOnce(bool) + Send>;

#[derive(Default)]
struct Slot {
    // Cancelling or consuming a job synchronously leaves its queue entry
    // behind. Reuse that entry for the next edit until the worker takes it.
    queued: bool,
    work: Option<Work>,
}

// One thread per resource set, not per editor. Only a weak reference to
// each nonempty slot is queued. Replacing a waiting query frees it at once.
pub(super) struct Worker {
    queue: Option<mpsc::Sender<Weak<Mutex<Slot>>>>,
    thread: Option<thread::JoinHandle<()>>,
}

impl Worker {
    pub fn start() -> Option<Arc<Self>> {
        let (tx, rx) = mpsc::channel::<Weak<Mutex<Slot>>>();
        let thread = thread::Builder::new()
            .name("prelude-pinyin".into())
            .spawn(move || {
                for slot in rx {
                    let job = slot.upgrade().and_then(|s| {
                        let mut slot = s.lock().ok()?;
                        slot.queued = false;
                        slot.work.take()
                    });
                    if let Some(job) = job {
                        job(true);
                    }
                }
            })
            .ok()?;
        Some(Arc::new(Self {
            queue: Some(tx),
            thread: Some(thread),
        }))
    }
}

impl Drop for Worker {
    fn drop(&mut self) {
        self.queue.take();
        // A plugin may be unloaded as soon as its last owner is destroyed.
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

pub(super) struct Lane<T> {
    worker: Arc<Worker>,
    slot: Arc<Mutex<Slot>>,
    input: UnixDatagram,
    wake: Arc<UnixDatagram>,
    reply: Option<mpsc::Receiver<Option<T>>>,
}

impl<T: Send + 'static> Lane<T> {
    pub fn open(worker: Arc<Worker>) -> io::Result<Self> {
        let (input, wake) = UnixDatagram::pair()?;
        input.set_nonblocking(true)?;
        wake.set_nonblocking(true)?;
        Ok(Self {
            worker,
            slot: Arc::default(),
            input,
            wake: Arc::new(wake),
            reply: None,
        })
    }

    pub fn fd(&self) -> i32 {
        self.input.as_raw_fd()
    }

    pub fn pending(&self) -> bool {
        self.reply.is_some()
    }

    pub fn cancel(&mut self) {
        self.reply = None;
        if let Ok(mut slot) = self.slot.lock() {
            slot.work = None;
        }
    }

    pub fn submit(&mut self, compute: impl FnOnce() -> T + Send + 'static) -> bool {
        let Ok(mut slot) = self.slot.lock() else {
            return false;
        };
        let (tx, rx) = mpsc::channel();
        let wake = Arc::clone(&self.wake);
        let job: Work = Box::new(move |notify| {
            let result = catch_unwind(AssertUnwindSafe(compute)).ok();
            // A new edit, reset or focus change drops the old receiver. No
            // callback ever dereferences a session pointer on this thread.
            if tx.send(result).is_ok() && notify {
                while let Err(e) = wake.send(&[1]) {
                    if e.kind() != io::ErrorKind::Interrupted {
                        break; // full means the event loop is already signalled
                    }
                }
            }
        });
        if !slot.queued {
            let Some(queue) = &self.worker.queue else {
                return false;
            };
            if queue.send(Arc::downgrade(&self.slot)).is_err() {
                return false;
            }
            slot.queued = true;
        }
        slot.work = Some(job);
        self.reply = Some(rx);
        true
    }

    // Outer None means "not ready", inner None means the decoder failed.
    pub fn take(&mut self, wait: bool) -> Option<Option<T>> {
        while self.input.recv(&mut [0]).is_ok() {}
        let rx = self.reply.as_ref()?;
        let result = if wait {
            // A confirmation is a barrier for this spelling only. If its
            // job hasn't started, claim it instead of waiting behind a
            // superseded query (possibly from another editor).
            let work = self.slot.lock().ok()?.work.take();
            if let Some(work) = work {
                work(false);
            }
            rx.recv().unwrap_or_default()
        } else {
            match rx.try_recv() {
                Ok(value) => value,
                Err(mpsc::TryRecvError::Empty) => return None,
                Err(mpsc::TryRecvError::Disconnected) => None,
            }
        };
        self.reply = None;
        Some(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    const LIMIT: Duration = Duration::from_secs(5);

    // Exercise the actual notification socket without racing the scheduler.
    fn wait_for_result<T: Send + 'static>(lane: &mut Lane<T>) -> Option<T> {
        lane.input.set_nonblocking(false).unwrap();
        lane.input.set_read_timeout(Some(LIMIT)).unwrap();
        assert_eq!(lane.input.recv(&mut [0]).unwrap(), 1);
        lane.input.set_nonblocking(true).unwrap();
        lane.take(false).unwrap()
    }

    #[test]
    fn blocked_query_does_not_hold_edits_or_another_editors_confirmation() {
        let worker = Worker::start().unwrap();
        let mut a = Lane::open(worker.clone()).unwrap();
        let mut b = Lane::open(worker).unwrap();
        let (started, ready) = mpsc::channel();
        let (resume, blocked) = mpsc::channel();
        let (ran, log) = mpsc::channel();
        assert!(a.submit(move || {
            started.send(()).unwrap();
            blocked.recv_timeout(LIMIT).is_ok()
        }));
        ready.recv_timeout(LIMIT).unwrap();
        assert_eq!(a.take(false), None);
        for i in 0..500 {
            let ran = ran.clone();
            assert!(b.submit(move || {
                ran.send(i).unwrap();
                i
            }));
            if i % 2 == 0 {
                b.cancel();
            }
        }
        // A confirmation consumes just the latest queued query. The old
        // prediction remains blocked until after the confirmation returns.
        assert_eq!(b.take(true), Some(Some(499)));
        assert_eq!(log.try_recv(), Ok(499));
        assert!(!b.pending());
        assert!(b.submit(|| 500));
        a.cancel();
        resume.send(()).unwrap();
        drop(ran);
        assert_eq!(wait_for_result(&mut b), Some(500));
        assert_eq!(log.try_recv(), Err(mpsc::TryRecvError::Disconnected));
        assert_eq!(a.take(false), None);
    }

    #[test]
    fn decoder_failure_does_not_kill_the_worker() {
        let mut lane = Lane::open(Worker::start().unwrap()).unwrap();
        assert!(lane.submit(|| panic!("simulated decode failure")));
        assert_eq!(wait_for_result(&mut lane), None);
        assert!(lane.submit(|| 42));
        assert_eq!(wait_for_result(&mut lane), Some(42));
    }
}
