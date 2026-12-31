use crate::daemon::MagiskD;
use base::{ResultExt, WriteExt, libc};
use nix::errno::Errno;
use nix::sys::epoll::{Epoll, EpollCreateFlags, EpollEvent, EpollFlags, EpollTimeout};
use nix::sys::eventfd::{EfdFlags, EventFd};
use nix::sys::signal::{SigSet, Signal};
use nix::sys::signalfd::{SfdFlags, SignalFd};
use std::collections::HashMap;
use std::io::{ErrorKind, Read};
use std::os::fd::{AsFd, FromRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::sync::Arc;
use std::sync::mpsc::{self, Receiver, Sender, SyncSender};
use std::time::Duration;

enum Completion {
    Client(UnixStream),
    Wait(SyncSender<i32>),
    Detached,
}

struct Session {
    child: i32,
    completion: Completion,
    pidfd: Option<OwnedFd>,
}

impl Session {
    fn register(&mut self, epoll: &Epoll, id: u64) {
        let watch = |fd: &dyn AsFd, key| {
            epoll
                .add(fd, EpollEvent::new(EpollFlags::EPOLLIN, key))
                .log()
                .is_ok()
        };
        let fd = unsafe { libc::syscall(libc::SYS_pidfd_open, self.child, 0) };
        self.pidfd = (fd >= 0)
            .then(|| unsafe { OwnedFd::from_raw_fd(fd as i32) })
            .filter(|fd| watch(fd, id + 1));
        if let Completion::Client(client) = &self.completion
            && !watch(client, id)
        {
            self.signal(libc::SIGHUP);
        }
    }

    fn exited(&mut self, epoll: &Epoll) -> bool {
        let Some(code) = command_status(self.child, libc::WNOHANG) else {
            return false;
        };
        match &mut self.completion {
            Completion::Client(client) => {
                client.write_pod(&code).ok();
                epoll.delete(client).ok();
            }
            Completion::Wait(tx) => {
                tx.try_send(code).ok();
            }
            Completion::Detached => {}
        }
        if let Some(fd) = &self.pidfd {
            epoll.delete(fd).ok();
        }
        true
    }

    fn forward(&mut self, epoll: &Epoll) {
        use libc::{SIGHUP, SIGINT, SIGQUIT, SIGTERM, SIGUSR1, SIGUSR2};
        let Completion::Client(client) = &mut self.completion else {
            return;
        };
        let mut byte = [0];
        let sig = match client.read(&mut byte) {
            Ok(1) => i32::from(byte[0]),
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::Interrupted) => return,
            _ => {
                // Hang up once, even if the command ignores SIGHUP.
                epoll.delete(client).ok();
                SIGHUP
            }
        };
        if matches!(sig, SIGHUP | SIGINT | SIGQUIT | SIGTERM | SIGUSR1 | SIGUSR2) {
            self.signal(sig);
        }
    }

    fn signal(&self, sig: i32) {
        // Before setsid the child has no group of its own and blocks signals.
        if unsafe { libc::killpg(self.child, sig) } < 0 && Errno::last() == Errno::ESRCH {
            unsafe { libc::kill(self.child, sig) };
        }
    }
}

type Task = Box<dyn FnOnce() -> Option<Session> + Send>;

pub struct ChildMonitor {
    pending: Sender<Task>,
    wake: Arc<EventFd>,
}

impl ChildMonitor {
    pub fn start() -> std::io::Result<Self> {
        let epoll = Epoll::new(EpollCreateFlags::EPOLL_CLOEXEC)?;
        let mut mask = SigSet::empty();
        mask.add(Signal::SIGCHLD);
        let signals = SignalFd::with_flags(&mask, SfdFlags::SFD_CLOEXEC | SfdFlags::SFD_NONBLOCK)?;
        let wake = Arc::new(EventFd::from_flags(
            EfdFlags::EFD_CLOEXEC | EfdFlags::EFD_NONBLOCK,
        )?);
        epoll.add(&signals, EpollEvent::new(EpollFlags::EPOLLIN, 0))?;
        epoll.add(&*wake, EpollEvent::new(EpollFlags::EPOLLIN, 1))?;
        let (pending, requests) = mpsc::channel();
        let notify = wake.clone();
        std::thread::Builder::new()
            .name("child-monitor".into())
            .spawn(move || Self::run(epoll, signals, notify, requests))?;
        Ok(Self { pending, wake })
    }

    fn submit(&self, task: impl FnOnce() -> Option<Session> + Send + 'static) -> bool {
        if self.pending.send(Box::new(task)).is_err() {
            return false;
        }
        while let Err(Errno::EINTR) = self.wake.write(1) {}
        true
    }

    // Only run short, nonblocking tasks on the monitor thread.
    pub fn spawn(
        &self,
        mut client: UnixStream,
        fork: impl FnOnce(&UnixStream) -> i32 + Send + 'static,
    ) {
        self.submit(move || {
            let child = fork(&client);
            if child <= 0 {
                client.write_pod(&-1).ok();
                return None;
            }
            Some(Session {
                child,
                completion: Completion::Client(client),
                pidfd: None,
            })
        });
    }

    fn watch(&self, child: i32, completion: Completion) -> bool {
        self.submit(move || {
            Some(Session {
                child,
                completion,
                pidfd: None,
            })
        })
    }

    fn run(epoll: Epoll, signals: SignalFd, wake: Arc<EventFd>, requests: Receiver<Task>) {
        let mut active = HashMap::<u64, Session>::new();
        let mut fallback = HashMap::<u64, Session>::new();
        let mut events = [EpollEvent::empty(); 32];
        // Unique even/odd pairs identify client/pidfd even after fd reuse.
        let mut next_id = 2;
        loop {
            let Ok(n) = epoll.wait(&mut events, EpollTimeout::NONE) else {
                continue;
            };
            for event in &events[..n] {
                match event.data() {
                    0 => {
                        // SIGCHLD can coalesce. Check only children without pidfds.
                        signals.read_signal().ok();
                        fallback.retain(|_, session| !session.exited(&epoll));
                    }
                    1 => {
                        wake.read().ok();
                        for mut session in requests.try_iter().filter_map(|task| task()) {
                            let id = next_id;
                            next_id += 2;
                            session.register(&epoll, id);
                            if session.pidfd.is_some() {
                                active.insert(id, session);
                            } else if !session.exited(&epoll) {
                                fallback.insert(id, session);
                            }
                        }
                    }
                    id if id & 1 != 0 => {
                        if active.get_mut(&(id - 1)).is_some_and(|s| s.exited(&epoll)) {
                            active.remove(&(id - 1));
                        }
                    }
                    id => {
                        if let Some(session) = active.get_mut(&id).or_else(|| fallback.get_mut(&id))
                        {
                            session.forward(&epoll);
                        }
                    }
                }
            }
        }
    }
}

fn command_status(child: i32, flags: i32) -> Option<i32> {
    let mut status = 0;
    loop {
        match unsafe { libc::waitpid(child, &mut status, flags) } {
            -1 if Errno::last() == Errno::EINTR => continue,
            -1 => return Some(-1),
            0 => return None,
            _ if libc::WIFSIGNALED(status) => return Some(128 + libc::WTERMSIG(status)),
            _ => return Some(libc::WEXITSTATUS(status)),
        }
    }
}

impl MagiskD {
    // Hand off ownership even when the caller will stop waiting before exit.
    fn watch_child(&self, child: i32, tx: Option<SyncSender<i32>>) {
        if let Some(monitor) = &self.child_monitor
            && monitor.watch(
                child,
                tx.clone().map_or(Completion::Detached, Completion::Wait),
            )
        {
            return;
        }
        // Keep the boot deadline even if the monitor failed to start.
        crate::thread::ThreadPool::exec_task(move || {
            if let Some(code) = command_status(child, 0)
                && let Some(tx) = tx
            {
                tx.try_send(code).ok();
            }
        });
    }

    pub fn wait_child(&self, child: i32, timeout_ms: i64) -> bool {
        if child <= 0 {
            return true;
        }
        if timeout_ms == 0 {
            self.watch_child(child, None);
            return true;
        }
        let (tx, rx) = mpsc::sync_channel(1);
        self.watch_child(child, Some(tx));
        if timeout_ms < 0 {
            rx.recv().is_ok()
        } else {
            rx.recv_timeout(Duration::from_millis(timeout_ms as u64))
                .is_ok()
        }
    }
}
