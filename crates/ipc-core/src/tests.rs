#![cfg(target_os = "linux")]

use std::fs;
use std::io::{ErrorKind, Read, Write};
use std::os::unix::fs::symlink;
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::sync::mpsc;
use std::thread;

use super::*;
use rustix::io::Errno;

static NEXT_DIRECTORY: AtomicU64 = AtomicU64::new(1);
static RUN_SOCKET_TESTS: Mutex<()> = Mutex::new(());

struct SocketDirectory(PathBuf);

impl SocketDirectory {
    fn new() -> Self {
        let path = std::env::temp_dir().join(format!(
            "rmux-am-{}-{}",
            std::process::id(),
            NEXT_DIRECTORY.fetch_add(1, Ordering::Relaxed),
        ));
        fs::create_dir(&path).unwrap();
        Self(path)
    }

    fn path(&self) -> &Path {
        &self.0
    }

    fn socket(&self) -> PathBuf {
        self.0.join("abc/am.sock")
    }
}

impl Drop for SocketDirectory {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn uid() -> u32 {
    rustix::process::getuid().as_raw()
}

fn probe(path: &Path) -> UnixStream {
    let stream = UnixStream::connect(path).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(3)))
        .unwrap();
    stream
        .set_write_timeout(Some(Duration::from_secs(3)))
        .unwrap();
    stream
}

fn finish(mut client: UnixStream) -> Vec<u8> {
    let mut response = Vec::new();
    match client.read_to_end(&mut response) {
        Ok(_) => {}
        Err(error) if error.kind() == ErrorKind::ConnectionReset => {}
        Err(error) => panic!("unexpected read error: {error}"),
    }
    response
}

fn exchange(path: &Path, payload: &[u8]) -> Vec<u8> {
    let mut client = probe(path);
    client.write_all(payload).unwrap();
    client.shutdown(std::net::Shutdown::Write).unwrap();
    finish(client)
}

fn echo() -> Arc<Dispatcher> {
    Arc::new(|command, _, _| Reply {
        status: 0,
        stdout: command.as_bytes().to_vec(),
        stderr: Vec::new(),
    })
}

#[test]
fn real_socket_preserves_utf8_nul_eof_identity_and_output_bounds() {
    let _serialized = RUN_SOCKET_TESTS.lock().unwrap();
    let directory = SocketDirectory::new();
    let path = directory.socket();
    let (observed, requests) = mpsc::channel();
    let dispatch = Arc::new(move |command: &str, peer: u32, id: u64| {
        observed.send((command.to_owned(), peer, id)).unwrap();
        match command {
            "oversized reply" => Reply {
                status: 0,
                stdout: vec![b'x'; protocol::MAX_OUTPUT_BYTES + 1],
                stderr: Vec::new(),
            },
            "bad exit" => Reply {
                status: 999,
                stdout: "雪".as_bytes().to_vec(),
                stderr: b"warning".to_vec(),
            },
            _ => Reply {
                status: 23,
                stdout: command.as_bytes().to_vec(),
                stderr: b"err".to_vec(),
            },
        }
    });
    let server = AmServer::start(directory.path(), &path, uid(), dispatch).unwrap();
    assert!(server.is_running());

    let mut client = probe(&path);
    for byte in "start '雪'".as_bytes() {
        client.write_all(&[*byte]).unwrap();
    }
    client.write_all(b"\0\xffignored").unwrap();
    assert_eq!(finish(client), "23\0start '雪'\0err".as_bytes());

    assert_eq!(exchange(&path, b"to-uri"), b"23\0to-uri\0err");
    let first = requests.recv_timeout(Duration::from_secs(1)).unwrap();
    let second = requests.recv_timeout(Duration::from_secs(1)).unwrap();
    assert_eq!(first.0, "start '雪'");
    assert_eq!(second.0, "to-uri");
    assert_eq!(first.1, uid());
    assert_eq!(second.1, uid());
    assert!(first.2 > 0 && second.2 > first.2);

    assert_eq!(exchange(&path, &[0xc2, 0, b'x']), b"1\0\0Input length = 1");
    assert_eq!(exchange(&path, &[0xe2, 0x82, 0]), b"1\0\0Input length = 2");
    assert_eq!(
        exchange(&path, b"oversized reply"),
        b"1\0\0Activity Manager output exceeded 256 KiB per stream"
    );
    assert_eq!(exchange(&path, b"bad exit"), "1\0雪\0warning".as_bytes());
    requests.recv_timeout(Duration::from_secs(1)).unwrap();
    requests.recv_timeout(Duration::from_secs(1)).unwrap();
    assert!(
        requests.try_recv().is_err(),
        "malformed requests never dispatch"
    );
    server.stop().unwrap();
    assert!(!server.is_running());
    assert!(!path.exists());
}

#[test]
fn request_limit_applies_only_before_terminator() {
    let _serialized = RUN_SOCKET_TESTS.lock().unwrap();
    let directory = SocketDirectory::new();
    let path = directory.socket();
    let dispatch = Arc::new(|command: &str, _, _| Reply {
        status: 0,
        stdout: command.len().to_string().into_bytes(),
        stderr: Vec::new(),
    });
    let server = AmServer::start(directory.path(), &path, uid(), dispatch).unwrap();
    let mut exact = vec![b'x'; protocol::MAX_REQUEST_BYTES];
    exact.extend_from_slice(b"\0garbage");
    assert_eq!(exchange(&path, &exact), b"0\x001048576\0");
    let mut client = probe(&path);
    client
        .write_all(&vec![b'x'; protocol::MAX_REQUEST_BYTES + 1])
        .unwrap();
    assert_eq!(
        finish(client),
        b"1\0\0Activity Manager request exceeds 1 MiB"
    );
    server.stop().unwrap();
}

#[test]
fn listener_restarts_and_unlinks_only_its_own_socket() {
    let _serialized = RUN_SOCKET_TESTS.lock().unwrap();
    let directory = SocketDirectory::new();
    let path = directory.socket();
    fs::create_dir(path.parent().unwrap()).unwrap();

    let outside_listener = UnixListener::bind(&path).unwrap();
    assert_eq!(
        AmServer::start(directory.path(), &path, uid(), echo())
            .err()
            .unwrap()
            .raw_os_error(),
        Some(Errno::ADDRINUSE.raw_os_error())
    );
    assert!(path.exists());
    drop(outside_listener);

    let server = AmServer::start(directory.path(), &path, uid(), echo()).unwrap();
    assert!(AmServer::start(directory.path(), &path, uid(), echo()).is_err());
    assert_eq!(
        exchange(&path, b"stale replacement"),
        b"0\0stale replacement\0"
    );
    server.stop().unwrap();

    let restarted = AmServer::start(directory.path(), &path, uid(), echo()).unwrap();
    assert_eq!(exchange(&path, b"restart"), b"0\0restart\0");
    fs::remove_file(&path).unwrap();
    fs::write(&path, b"replacement").unwrap();
    restarted.stop().unwrap();
    assert_eq!(fs::read(&path).unwrap(), b"replacement");
}

#[test]
fn listener_rejects_non_socket_entries_and_escaping_parents() {
    let _serialized = RUN_SOCKET_TESTS.lock().unwrap();
    let directory = SocketDirectory::new();
    let outside = SocketDirectory::new();
    let path = directory.socket();
    symlink(outside.path(), path.parent().unwrap()).unwrap();
    assert!(AmServer::start(directory.path(), &path, uid(), echo()).is_err());
    assert!(!outside.path().join("am.sock").exists());
    assert!(AmServer::start(directory.path(), &outside.socket(), uid(), echo()).is_err());

    fs::remove_file(path.parent().unwrap()).unwrap();
    fs::create_dir(path.parent().unwrap()).unwrap();
    fs::write(&path, b"regular").unwrap();
    assert!(AmServer::start(directory.path(), &path, uid(), echo()).is_err());
    assert_eq!(fs::read(&path).unwrap(), b"regular");

    assert!(peer_is_allowed(10001, 10001));
    assert!(peer_is_allowed(0, 10001));
    assert!(!peer_is_allowed(10002, 10001));
}

#[test]
fn a_partial_request_expires_without_dispatch() {
    let _serialized = RUN_SOCKET_TESTS.lock().unwrap();
    let directory = SocketDirectory::new();
    let path = directory.socket();
    let (observed, dispatched) = mpsc::channel();
    let dispatcher = Arc::new(move |_: &str, _, _| {
        observed.send(()).unwrap();
        Reply::default()
    });
    let server = AmServer::start_with_deadline(
        directory.path(),
        &path,
        uid(),
        dispatcher,
        Duration::from_millis(100),
    )
    .unwrap();
    let mut client = probe(&path);
    client.write_all(b"incomplete").unwrap();
    assert!(finish(client).is_empty());
    assert!(dispatched.try_recv().is_err());
    server.stop().unwrap();
}

#[test]
fn blocking_dispatch_releases_capacity_only_after_return_across_restarts() {
    let _serialized = RUN_SOCKET_TESTS.lock().unwrap();
    let directory = SocketDirectory::new();
    let path = directory.socket();
    let (entered, entry) = mpsc::channel();

    struct Release(Arc<(Mutex<bool>, Condvar)>);
    impl Drop for Release {
        fn drop(&mut self) {
            *self.0.0.lock().unwrap() = true;
            self.0.1.notify_all();
        }
    }
    let release = Release(Arc::new((Mutex::new(false), Condvar::new())));
    let barrier = Arc::clone(&release.0);
    let dispatch = Arc::new(move |_: &str, _, _| {
        entered.send(()).unwrap();
        let (lock, wake) = &*barrier;
        let blocking = lock.lock().unwrap();
        drop(wake.wait_while(blocking, |released| !*released).unwrap());
        Reply {
            status: 0,
            stdout: b"too late".to_vec(),
            stderr: Vec::new(),
        }
    });

    let server = AmServer::start_with_deadline(
        directory.path(),
        &path,
        uid(),
        dispatch,
        Duration::from_millis(750),
    )
    .unwrap();
    let clients = (0..MAX_CLIENTS)
        .map(|_| {
            let mut client = probe(&path);
            client.write_all(b"block\0").unwrap();
            client
        })
        .collect::<Vec<_>>();
    for _ in 0..MAX_CLIENTS {
        entry.recv_timeout(Duration::from_secs(2)).unwrap();
    }

    for client in clients {
        assert!(finish(client).is_empty(), "no reply after the deadline");
    }
    assert_eq!(workers().unwrap().capacity.available_permits(), 0);
    server.stop().unwrap();

    let restarted = AmServer::start(directory.path(), &path, uid(), echo()).unwrap();
    let mut refused = probe(&path);
    let _ = refused.write_all(b"no capacity\0");
    assert!(finish(refused).is_empty());

    drop(release);
    let deadline = std::time::Instant::now() + Duration::from_secs(3);
    while workers().unwrap().capacity.available_permits() != MAX_CLIENTS {
        assert!(std::time::Instant::now() < deadline);
        thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(exchange(&path, b"available"), b"0\0available\0");
    restarted.stop().unwrap();
}
