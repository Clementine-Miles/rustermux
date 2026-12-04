#![forbid(unsafe_code)]

//! Bounded, application-scoped Activity Manager Unix transport for Linux and Android.

mod endpoint;
mod protocol;

use std::io;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

use endpoint::Endpoint;
use protocol::{RequestError, read_request};
use tokio::net::{UnixListener, UnixStream};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::{OwnedSemaphorePermit, Semaphore, oneshot};
use tokio::time::{Instant, timeout_at};

pub use protocol::Reply;

const MAX_CLIENTS: usize = 4;
const REQUEST_DEADLINE: Duration = Duration::from_secs(10);
static NEXT_REQUEST_ID: AtomicU64 = AtomicU64::new(1);

/// The one strict UTF-8 command, authenticated peer UID, and server-generated request ID.
pub type Dispatcher = dyn Fn(&str, u32, u64) -> Reply + Send + Sync + 'static;

struct Workers {
    runtime: Runtime,
    capacity: Arc<Semaphore>,
}

fn workers() -> io::Result<&'static Workers> {
    // A listener restart must neither add blocking workers nor wait for a
    // framework call that already owns one. The runtime lasts for the process.
    static WORKERS: OnceLock<io::Result<Workers>> = OnceLock::new();
    WORKERS
        .get_or_init(|| {
            Ok(Workers {
                runtime: Builder::new_multi_thread()
                    .worker_threads(1)
                    .max_blocking_threads(MAX_CLIENTS)
                    .thread_name("rustermux-am")
                    .enable_io()
                    .enable_time()
                    .build()?,
                capacity: Arc::new(Semaphore::new(MAX_CLIENTS)),
            })
        })
        .as_ref()
        .map_err(|failure| io::Error::new(failure.kind(), failure.to_string()))
}

/// A listener handle. The underlying runtime and admitted work outlive a handle.
pub struct AmServer {
    state: Arc<ListenerState>,
}

impl AmServer {
    /// Binds immediately. The parent must be under the supplied app-private files root.
    pub fn start(
        files_root: &Path,
        socket_path: &Path,
        app_uid: u32,
        dispatch: Arc<Dispatcher>,
    ) -> io::Result<Self> {
        Self::start_with_deadline(files_root, socket_path, app_uid, dispatch, REQUEST_DEADLINE)
    }

    fn start_with_deadline(
        files_root: &Path,
        socket_path: &Path,
        app_uid: u32,
        dispatch: Arc<Dispatcher>,
        request_deadline: Duration,
    ) -> io::Result<Self> {
        let workers = workers()?;
        let (endpoint, listener) = Endpoint::bind(files_root, socket_path, app_uid)?;
        let _runtime = workers.runtime.enter();
        let listener = UnixListener::from_std(listener)?;
        let (stop, stopped) = oneshot::channel();
        let state = Arc::new(ListenerState {
            phase: Mutex::new(Phase::Running(stop)),
            done: Condvar::new(),
        });
        let generation = Generation {
            listener,
            _endpoint: endpoint,
            notification: NotifyOnDrop {
                state: Arc::clone(&state),
                error: None,
            },
        };
        let capacity = Arc::clone(&workers.capacity);
        workers.runtime.spawn(async move {
            let mut generation = generation;
            generation.notification.error = generation
                .accept(stopped, capacity, app_uid, dispatch, request_deadline)
                .await
                .err()
                .map(|error| {
                    error
                        .raw_os_error()
                        .unwrap_or(rustix::io::Errno::IO.raw_os_error())
                });
        });
        Ok(Self { state })
    }

    pub fn is_running(&self) -> bool {
        matches!(*self.state.phase(), Phase::Running(_))
    }

    /// Stops admission and waits only for the listener and its path to be released.
    /// Admitted requests can finish using the shared process-wide budget.
    pub fn stop(&self) -> io::Result<()> {
        self.state.request_stop();
        let phase = self
            .state
            .done
            .wait_while(self.state.phase(), |phase| {
                !matches!(phase, Phase::Stopped(_))
            })
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Phase::Stopped(Some(errno)) = *phase {
            return Err(io::Error::from_raw_os_error(errno));
        }
        Ok(())
    }
}

impl Drop for AmServer {
    fn drop(&mut self) {
        self.state.request_stop();
    }
}

enum Phase {
    Running(oneshot::Sender<()>),
    Stopping,
    Stopped(Option<i32>),
}

struct ListenerState {
    phase: Mutex<Phase>,
    done: Condvar,
}

impl ListenerState {
    fn phase(&self) -> std::sync::MutexGuard<'_, Phase> {
        self.phase
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn request_stop(&self) {
        let mut phase = self.phase();
        if matches!(*phase, Phase::Running(_))
            && let Phase::Running(stop) = std::mem::replace(&mut *phase, Phase::Stopping)
        {
            let _ = stop.send(());
        }
    }
}

struct NotifyOnDrop {
    state: Arc<ListenerState>,
    error: Option<i32>,
}

impl Drop for NotifyOnDrop {
    fn drop(&mut self) {
        *self.state.phase() = Phase::Stopped(self.error);
        self.state.done.notify_all();
    }
}

struct Generation {
    // Drop order matters. Close, unlink our inode, then acknowledge stop.
    listener: UnixListener,
    _endpoint: Endpoint,
    notification: NotifyOnDrop,
}

impl Generation {
    async fn accept(
        &self,
        mut stopped: oneshot::Receiver<()>,
        capacity: Arc<Semaphore>,
        app_uid: u32,
        dispatch: Arc<Dispatcher>,
        request_deadline: Duration,
    ) -> io::Result<()> {
        loop {
            tokio::select! {
                biased;
                _ = &mut stopped => return Ok(()),
                accepted = self.listener.accept() => match accepted {
                    Ok((stream, _)) => {
                        let Ok(peer) = stream.peer_cred() else {
                            continue;
                        };
                        if !peer_is_allowed(peer.uid(), app_uid) {
                            continue;
                        }
                        let Ok(permit) = Arc::clone(&capacity).try_acquire_owned() else {
                            continue;
                        };
                        let deadline = Instant::now() + request_deadline;
                        tokio::spawn(handle(
                            stream,
                            Arc::new(permit),
                            Arc::clone(&dispatch),
                            peer.uid(),
                            deadline,
                        ));
                    }
                    Err(failure) if failure.kind() == io::ErrorKind::Interrupted
                        || failure.kind() == io::ErrorKind::ConnectionAborted => continue,
                    Err(failure) => return Err(failure),
                }
            }
        }
    }
}

fn peer_is_allowed(peer_uid: u32, app_uid: u32) -> bool {
    peer_uid == app_uid || peer_uid == 0
}

async fn handle(
    mut stream: UnixStream,
    lease: Arc<OwnedSemaphorePermit>,
    dispatch: Arc<Dispatcher>,
    peer_uid: u32,
    deadline: Instant,
) {
    let _ = timeout_at(deadline, async {
        let reply = match read_request(&mut stream).await {
            Ok(command) => {
                // Share the same admission permit between transport and dispatcher.
                // Dropping the task's JoinHandle does not cancel a started Binder call.
                if Instant::now() >= deadline {
                    return;
                }
                let Ok(request_id) =
                    NEXT_REQUEST_ID.try_update(Ordering::Relaxed, Ordering::Relaxed, |next| {
                        next.checked_add(1)
                    })
                else {
                    return;
                };
                let worker_lease = Arc::clone(&lease);
                let dispatched = tokio::task::spawn_blocking(move || {
                    let _permit = worker_lease;
                    (Instant::now() < deadline).then(|| dispatch(&command, peer_uid, request_id))
                });
                match dispatched.await {
                    Ok(Some(reply)) => reply,
                    Ok(None) => return,
                    Err(_) => Reply::failure("Activity Manager dispatcher failed"),
                }
            }
            Err(RequestError::TooLong) => Reply::failure("Activity Manager request exceeds 1 MiB"),
            Err(RequestError::InvalidUtf8(length)) => {
                Reply::failure(format!("Input length = {length}"))
            }
            Err(RequestError::Io(failure)) => Reply::failure(failure.to_string()),
        };
        if Instant::now() < deadline {
            let _ = reply.write_to(&mut stream).await;
        }
    })
    .await;
    drop(lease);
}

#[cfg(test)]
mod tests;
