use std::collections::HashSet;
use std::ffi::OsString;
use std::fs;
use std::io;
use std::os::fd::{AsRawFd, OwnedFd};
use std::os::unix::ffi::OsStrExt;
use std::os::unix::net::UnixListener;
use std::path::{Component, Path, PathBuf};
use std::sync::{Mutex, OnceLock};

use rustix::fs::{self as unix_fs, AtFlags, FileType, Mode, OFlags, Stat};
use rustix::io::Errno;
use rustix::net::{self, AddressFamily, SocketAddrUnix, SocketFlags, SocketType};

const BACKLOG: i32 = 8;

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
struct PathKey {
    directory_device: u64,
    directory_inode: u64,
    basename: OsString,
}

fn active_paths() -> &'static Mutex<HashSet<PathKey>> {
    static ACTIVE_PATHS: OnceLock<Mutex<HashSet<PathKey>>> = OnceLock::new();
    ACTIVE_PATHS.get_or_init(Mutex::default)
}

/// Owns the link for one listener generation, not the listening descriptor itself.
pub(crate) struct Endpoint {
    directory: OwnedFd,
    key: PathKey,
    bound: Option<Stat>,
}

impl Endpoint {
    pub(crate) fn bind(
        files_root: &Path,
        path: &Path,
        app_uid: u32,
    ) -> io::Result<(Self, UnixListener)> {
        if !files_root.is_absolute() || !path.is_absolute() {
            return Err(Errno::INVAL.into());
        }
        // Require the advertised path to fit in a Linux Unix-domain sockaddr.
        if path.as_os_str().as_bytes().len() >= 108 {
            return Err(Errno::NAMETOOLONG.into());
        }
        let relative = path.strip_prefix(files_root).map_err(|_| Errno::ACCESS)?;
        let basename = relative.file_name().ok_or(Errno::INVAL)?;
        // Open the app's files directory through the platform's canonical path.
        // All app-controlled child components use descriptor-relative NOFOLLOW.
        let root = fs::canonicalize(files_root)?;
        let flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
        let mut directory = unix_fs::open(root, flags, Mode::empty())?;
        require_owned_directory(&directory, app_uid)?;
        for component in relative.parent().ok_or(Errno::INVAL)?.components() {
            let Component::Normal(name) = component else {
                return Err(Errno::INVAL.into());
            };
            directory = match unix_fs::openat(&directory, name, flags, Mode::empty()) {
                Ok(next) => next,
                Err(Errno::NOENT) => {
                    match unix_fs::mkdirat(&directory, name, Mode::RUSR | Mode::WUSR | Mode::XUSR) {
                        Ok(()) | Err(Errno::EXIST) => {}
                        Err(failure) => return Err(failure.into()),
                    }
                    unix_fs::openat(&directory, name, flags, Mode::empty())?
                }
                Err(failure) => return Err(failure.into()),
            };
            require_owned_directory(&directory, app_uid)?;
        }
        let stat = unix_fs::fstat(&directory)?;
        let key = PathKey {
            directory_device: stat.st_dev,
            directory_inode: stat.st_ino,
            basename: basename.to_owned(),
        };
        if !active_paths()
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .insert(key.clone())
        {
            return Err(Errno::ADDRINUSE.into());
        }

        let mut endpoint = Self {
            directory,
            key,
            bound: None,
        };
        let address = SocketAddrUnix::new(endpoint.anchored_path())?;
        endpoint.reclaim_stale(&address, app_uid)?;
        let socket = new_socket()?;
        net::bind(&socket, &address)?;
        let bound = endpoint.stat_path()?;
        if !is_socket_owned_by(&bound, app_uid) {
            return Err(Errno::ACCESS.into());
        }
        endpoint.bound = Some(bound);
        net::listen(&socket, BACKLOG)?;
        Ok((endpoint, socket.into()))
    }

    fn anchored_path(&self) -> PathBuf {
        // Linux has no bindat. Address the opened parent by descriptor to keep
        // bind and stale-socket probing rooted even if a directory is renamed.
        Path::new("/proc/self/fd")
            .join(self.directory.as_raw_fd().to_string())
            .join(&self.key.basename)
    }

    fn stat_path(&self) -> rustix::io::Result<Stat> {
        unix_fs::statat(
            &self.directory,
            &self.key.basename,
            AtFlags::SYMLINK_NOFOLLOW,
        )
    }

    fn reclaim_stale(&self, address: &SocketAddrUnix, app_uid: u32) -> io::Result<()> {
        let old = match self.stat_path() {
            Ok(old) if is_socket_owned_by(&old, app_uid) => old,
            Ok(_) => return Err(Errno::ACCESS.into()),
            Err(Errno::NOENT) => return Ok(()),
            Err(failure) => return Err(failure.into()),
        };
        let probe = new_socket()?;
        let result = loop {
            match net::connect(&probe, address) {
                Err(Errno::INTR) => continue,
                result => break result,
            }
        };
        if result != Err(Errno::CONNREFUSED) {
            return Err(Errno::ADDRINUSE.into());
        }
        let current = self.stat_path()?;
        if !is_socket_owned_by(&current, app_uid) || !same_entry(&old, &current) {
            return Err(Errno::ADDRINUSE.into());
        }
        unix_fs::unlinkat(&self.directory, &self.key.basename, AtFlags::empty())?;
        Ok(())
    }
}

impl Drop for Endpoint {
    fn drop(&mut self) {
        if let Some(bound) = &self.bound
            && self.stat_path().is_ok_and(|current| {
                is_socket_owned_by(&current, bound.st_uid) && same_entry(bound, &current)
            })
        {
            let _ = unix_fs::unlinkat(&self.directory, &self.key.basename, AtFlags::empty());
        }
        active_paths()
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .remove(&self.key);
    }
}

fn require_owned_directory(directory: &OwnedFd, app_uid: u32) -> io::Result<()> {
    if unix_fs::fstat(directory)?.st_uid == app_uid {
        Ok(())
    } else {
        Err(Errno::ACCESS.into())
    }
}

fn is_socket_owned_by(stat: &Stat, app_uid: u32) -> bool {
    stat.st_uid == app_uid && FileType::from_raw_mode(stat.st_mode) == FileType::Socket
}

fn same_entry(old: &Stat, current: &Stat) -> bool {
    old.st_dev == current.st_dev && old.st_ino == current.st_ino
}

fn new_socket() -> rustix::io::Result<OwnedFd> {
    net::socket_with(
        AddressFamily::UNIX,
        SocketType::STREAM,
        SocketFlags::NONBLOCK | SocketFlags::CLOEXEC,
        None,
    )
}
