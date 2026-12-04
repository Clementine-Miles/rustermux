use crate::document::MAX_BYTES;

use rustix::fs::{self, AtFlags, CWD, FlockOperation, Mode, OFlags, RenameFlags};
use rustix::io::Errno;
use std::fs::File;
use std::io::{self, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

const CONFIG: &str = "config.toml";
const LOCK: &str = ".config.lock";
const DIRECTORY_FLAGS: OFlags = OFlags::RDONLY
    .union(OFlags::DIRECTORY)
    .union(OFlags::NOFOLLOW)
    .union(OFlags::CLOEXEC);
const FILE_FLAGS: OFlags = OFlags::NOFOLLOW
    .union(OFlags::CLOEXEC)
    .union(OFlags::NONBLOCK);
const FILE_MODE: Mode = Mode::RUSR.union(Mode::WUSR);

// POSIX record locks serialize processes. They do not serialize threads in one process.
static LOCAL_WRITER: Mutex<()> = Mutex::new(());
static TEMPORARY_SEQUENCE: AtomicU64 = AtomicU64::new(0);

pub enum Initialization {
    Installed,
    Existing(String),
}

/// Open the configuration below the Android adapter's trusted app files directory.
pub fn read_config(home: &Path) -> io::Result<Option<String>> {
    optional(open_config_directory(home, false).and_then(|directory| read_file(&directory, CONFIG)))
}

pub fn initialize_config(home: &Path, source: &str) -> io::Result<Initialization> {
    validate_size(source.len())?;
    let directory = open_config_directory(home, true)?;
    with_lock(&directory, |lock| {
        if let Some(current) = optional(read_file(&directory, CONFIG))? {
            return Ok(Initialization::Existing(current));
        }

        let temporary = write_temporary(&directory, source)?;
        require_same_entry(&directory, LOCK, lock)?;
        require_same_entry(&directory, &temporary.name, &temporary.file)?;
        match fs::renameat_with(
            &directory,
            temporary.name.as_str(),
            &directory,
            CONFIG,
            RenameFlags::NOREPLACE,
        ) {
            Ok(()) => {
                sync_directory(&directory);
                Ok(Initialization::Installed)
            }
            Err(Errno::EXIST) => Ok(Initialization::Existing(read_file(&directory, CONFIG)?)),
            Err(problem) => Err(problem.into()),
        }
    })
}

/// Serialize a complete read, validation and edit with cooperating writers. The
/// borrow confines the advisory lock to this Rust call.
pub fn with_config_writer<T, E: From<io::Error>>(
    home: &Path,
    operation: impl FnOnce(ConfigWriter<'_>) -> Result<T, E>,
) -> Result<T, E> {
    let directory = open_config_directory(home, false)?;
    with_lock(&directory, |lock| {
        operation(ConfigWriter {
            directory: &directory,
            lock,
        })
    })
}

pub struct ConfigWriter<'a> {
    directory: &'a File,
    lock: &'a File,
}

impl ConfigWriter<'_> {
    pub fn read(&self) -> io::Result<String> {
        read_file(self.directory, CONFIG)
    }

    pub fn compare_and_replace(&self, expected: &str, source: &str) -> io::Result<()> {
        validate_size(expected.len())?;
        validate_size(source.len())?;
        if expected == source {
            return require_unchanged(self.directory, expected);
        }

        let temporary = write_temporary(self.directory, source)?;
        require_same_entry(self.directory, LOCK, self.lock)?;
        require_same_entry(self.directory, &temporary.name, &temporary.file)?;
        // Independent editors may ignore the advisory lock. This check narrows their race
        // window, but does not make rename an atomic compare-and-swap with arbitrary writers.
        require_unchanged(self.directory, expected)?;
        fs::renameat(
            self.directory,
            temporary.name.as_str(),
            self.directory,
            CONFIG,
        )?;
        sync_directory(self.directory);
        Ok(())
    }
}

pub fn read_checkpoint(path: &Path) -> io::Result<Option<String>> {
    optional(open_parent(path).and_then(|(directory, name)| read_file(&directory, name)))
}

/// Refresh recovery only if the validated source still matches the authoritative file.
pub fn write_checkpoint(home: &Path, path: &Path, source: &str) -> io::Result<()> {
    validate_size(source.len())?;
    let config = open_config_directory(home, false)?;
    let (directory, name) = open_parent(path)?;
    with_lock(&config, |lock| {
        require_unchanged(&config, source)?;
        if let Some(previous) = optional(open_file(&directory, name, OFlags::RDONLY))?
            && read_text(previous).is_ok_and(|old| old == source)
        {
            return Ok(());
        }

        let temporary = write_temporary(&directory, source)?;
        require_same_entry(&config, LOCK, lock)?;
        require_same_entry(&directory, &temporary.name, &temporary.file)?;
        require_unchanged(&config, source)?;
        fs::renameat(&directory, temporary.name.as_str(), &directory, name)?;
        sync_directory(&directory);
        Ok(())
    })
}

/// Resolve a custom font as the Java UI does, then validate the same descriptor that is read.
pub fn validate_font(home: &Path, font: &str) -> io::Result<PathBuf> {
    fn check(home: &Path, font: &str) -> io::Result<PathBuf> {
        let path = if font == "~" {
            home.to_path_buf()
        } else {
            home.join(font.strip_prefix("~/").unwrap_or(font))
        };

        // Apply the configuration's lexical normalization before resolving symlinks.
        let mut normalized = PathBuf::new();
        for component in path.components() {
            if component == Component::ParentDir {
                normalized.pop();
            } else {
                normalized.push(component);
            }
        }

        let real_home = home.canonicalize()?;
        let real_file = normalized.canonicalize()?;
        let relative = real_file
            .strip_prefix(&real_home)
            .map_err(io::Error::other)?;
        let name = relative
            .file_name()
            .ok_or_else(|| io::Error::other("Expected a font file."))?;

        // Canonicalization allows existing links whose resolved target is inside home. Walk
        // the resolved components with no-follow opens so they cannot be replaced with links
        // between canonicalization and the header read.
        let mut directory = File::from(fs::open(&real_home, DIRECTORY_FLAGS, Mode::empty())?);
        for component in relative
            .parent()
            .expect("file name has a parent")
            .components()
        {
            directory = open_directory(&directory, component.as_os_str(), false)?;
        }
        let mut file = open_file(&directory, name, OFlags::RDONLY)?;
        if !(12..=64 * 1024 * 1024).contains(&file.metadata()?.len()) {
            return Err(io::Error::other("Invalid font size."));
        }
        let mut header = [0; 4];
        file.read_exact(&mut header)?;
        if !matches!(&header, b"\x00\x01\x00\x00" | b"OTTO" | b"ttcf" | b"true") {
            return Err(io::Error::other("Invalid font signature."));
        }
        Ok(real_file)
    }

    check(home, font).map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            "fonts.custom-path must point to a readable TrueType or OpenType font under the Termux home directory.",
        )
    })
}

fn open_parent(path: &Path) -> io::Result<(File, &std::ffi::OsStr)> {
    if !path.is_absolute() || path.components().any(|part| part == Component::ParentDir) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Expected an absolute app-private path.",
        ));
    }
    let parent = path
        .parent()
        .ok_or_else(|| io::Error::other("Missing parent directory."))?;
    let name = path
        .file_name()
        .ok_or_else(|| io::Error::other("Missing file name."))?;
    // Ancestors of the adapter-supplied app directory may use Android aliases. The
    // final app directory and every component below the anchor must be real objects.
    let directory = fs::openat(CWD, parent, DIRECTORY_FLAGS, Mode::empty())?;
    Ok((File::from(directory), name))
}

fn open_config_directory(home: &Path, create: bool) -> io::Result<File> {
    let (files, name) = open_parent(home)?;
    let home = open_directory(&files, name, create)?;
    let config = open_directory(&home, ".config", create)?;
    open_directory(&config, "rustermux", create)
}

fn open_directory(
    parent: &File,
    name: impl AsRef<std::ffi::OsStr>,
    create: bool,
) -> io::Result<File> {
    let name = name.as_ref();
    let descriptor = match fs::openat(parent, name, DIRECTORY_FLAGS, Mode::empty()) {
        Err(Errno::NOENT) if create => {
            match fs::mkdirat(parent, name, FILE_MODE | Mode::XUSR) {
                Ok(()) | Err(Errno::EXIST) => {}
                Err(problem) => return Err(problem.into()),
            }
            fs::openat(parent, name, DIRECTORY_FLAGS, Mode::empty())
        }
        result => result,
    };
    match descriptor {
        Ok(directory) => Ok(File::from(directory)),
        Err(Errno::LOOP | Errno::NOTDIR) => Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Use regular directories for ~/.config/rustermux.",
        )),
        Err(problem) => Err(problem.into()),
    }
}

fn open_file(
    directory: &File,
    name: impl AsRef<std::ffi::OsStr>,
    flags: OFlags,
) -> io::Result<File> {
    let descriptor = fs::openat(directory, name.as_ref(), flags | FILE_FLAGS, FILE_MODE)?;
    let file = File::from(descriptor);
    if !file.metadata()?.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "Expected a regular configuration file.",
        ));
    }
    Ok(file)
}

fn with_lock<T, E: From<io::Error>>(
    directory: &File,
    operation: impl FnOnce(&File) -> Result<T, E>,
) -> Result<T, E> {
    let _process = LOCAL_WRITER
        .lock()
        .map_err(|_| io::Error::other("Configuration writer unavailable."))?;
    let lock = open_file(directory, LOCK, OFlags::WRONLY | OFlags::CREATE)?;
    loop {
        match fs::fcntl_lock(&lock, FlockOperation::LockExclusive) {
            Ok(()) => break,
            Err(Errno::INTR) => continue,
            Err(problem) => return Err(io::Error::from(problem).into()),
        }
    }
    require_same_entry(directory, LOCK, &lock)?;
    // Drop the file before the local guard. Closing it releases the POSIX lock.
    operation(&lock)
}

fn read_file(directory: &File, name: impl AsRef<std::ffi::OsStr>) -> io::Result<String> {
    read_text(open_file(directory, name, OFlags::RDONLY)?)
}

fn read_text(mut file: File) -> io::Result<String> {
    let size = file.metadata()?.len();
    if size > MAX_BYTES as u64 {
        return Err(too_large());
    }

    let mut bytes = Vec::with_capacity(size as usize);
    let mut buffer = [0; 8192];
    loop {
        let count = match file.read(&mut buffer) {
            Ok(0) => break,
            Ok(count) => count,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        };
        let total = bytes.len() + count;
        validate_size(total)?;
        if total > bytes.capacity() {
            bytes.reserve_exact(count);
        }
        bytes.extend_from_slice(&buffer[..count]);
    }

    String::from_utf8(bytes).map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            "Configuration is not valid UTF-8.",
        )
    })
}

fn too_large() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        format!("Configuration exceeds {MAX_BYTES} bytes."),
    )
}

fn validate_size(size: usize) -> io::Result<()> {
    if size > MAX_BYTES {
        Err(too_large())
    } else {
        Ok(())
    }
}

fn optional<T>(result: io::Result<T>) -> io::Result<Option<T>> {
    match result {
        Ok(value) => Ok(Some(value)),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(error),
    }
}

fn require_unchanged(directory: &File, expected: &str) -> io::Result<()> {
    if optional(read_file(directory, CONFIG))?.as_deref() != Some(expected) {
        return Err(io::Error::other(
            "The file changed while saving. Reload it and try again.",
        ));
    }
    Ok(())
}

fn require_same_entry(directory: &File, name: &str, opened: &File) -> io::Result<()> {
    let current = fs::statat(directory, name, AtFlags::SYMLINK_NOFOLLOW)?;
    let original = fs::fstat(opened)?;
    if current.st_dev != original.st_dev || current.st_ino != original.st_ino {
        return Err(io::Error::other(
            "A configuration directory entry was replaced while saving.",
        ));
    }
    Ok(())
}

struct TemporaryFile<'a> {
    directory: &'a File,
    name: String,
    file: File,
}

impl Drop for TemporaryFile<'_> {
    fn drop(&mut self) {
        if require_same_entry(self.directory, &self.name, &self.file).is_ok() {
            let _ = fs::unlinkat(self.directory, self.name.as_str(), AtFlags::empty());
        }
    }
}

fn write_temporary<'a>(directory: &'a File, source: &str) -> io::Result<TemporaryFile<'a>> {
    for _ in 0..32 {
        let sequence = TEMPORARY_SEQUENCE.fetch_add(1, Ordering::Relaxed);
        let name = format!(".config-{}-{sequence}.tmp", std::process::id());
        let file = match open_file(
            directory,
            &name,
            OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL,
        ) {
            Ok(file) => file,
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(error),
        };
        let mut temporary = TemporaryFile {
            directory,
            name,
            file,
        };
        temporary.file.write_all(source.as_bytes())?;
        temporary.file.sync_all()?;
        return Ok(temporary);
    }
    Err(io::Error::other(
        "Could not reserve a temporary configuration file.",
    ))
}

fn sync_directory(directory: &File) {
    // The replacement is already atomic. Some Android storage does not support directory fsync.
    let _ = directory.sync_all();
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::{MetadataExt, symlink};
    use std::process::Command;

    const FIRST: &str = "# comment\r\nversion = 1\r\n";
    const SECOND: &str = "version = 1\n";

    struct Fixture(PathBuf);

    impl Fixture {
        fn new() -> Self {
            loop {
                let sequence = TEMPORARY_SEQUENCE.fetch_add(1, Ordering::Relaxed);
                let dir = std::env::temp_dir().join(format!(
                    "rustermux-config-{}-{sequence}",
                    std::process::id()
                ));
                match std::fs::create_dir(&dir) {
                    Ok(()) => return Self(dir),
                    Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
                    Err(error) => panic!("{error}"),
                }
            }
        }

        fn home(&self) -> PathBuf {
            self.0.join("home")
        }

        fn config(&self) -> PathBuf {
            self.home().join(".config/rustermux").join(CONFIG)
        }

        fn checkpoint(&self) -> PathBuf {
            self.0.join("checkpoint.toml")
        }

        fn initialize(&self) {
            assert!(matches!(
                initialize_config(&self.home(), FIRST).unwrap(),
                Initialization::Installed
            ));
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            std::fs::remove_dir_all(&self.0).unwrap();
        }
    }

    fn compare_and_replace_config(home: &Path, expected: &str, source: &str) -> io::Result<()> {
        with_config_writer(home, |writer| writer.compare_and_replace(expected, source))
    }

    #[test]
    fn cooperating_writers_read_edits_in_order() {
        let f = Fixture::new();
        f.initialize();
        let home = f.home();
        std::thread::scope(|threads| {
            let (entered, first_locked) = std::sync::mpsc::channel();
            let (attempt, second_attempted) = std::sync::mpsc::channel();
            let first_home = &home;
            let first = threads.spawn(move || {
                with_config_writer(first_home, |writer| -> io::Result<()> {
                    let previous = writer.read()?;
                    entered.send(()).unwrap();
                    second_attempted.recv().unwrap();
                    writer.compare_and_replace(&previous, &(previous.clone() + "first = 1\r\n"))
                })
                .unwrap();
            });
            first_locked.recv().unwrap();
            let second_home = &home;
            let second = threads.spawn(move || {
                attempt.send(()).unwrap();
                with_config_writer(second_home, |writer| -> io::Result<()> {
                    let previous = writer.read()?;
                    assert!(previous.contains("first = 1"));
                    writer.compare_and_replace(&previous, &(previous.clone() + "second = 2\r\n"))
                })
                .unwrap();
            });
            first.join().unwrap();
            second.join().unwrap();
        });
        assert_eq!(
            read_config(&home).unwrap().unwrap(),
            FIRST.to_owned() + "first = 1\r\nsecond = 2\r\n"
        );
    }

    #[test]
    fn initialization_preserves_an_existing_authoritative_file_and_compares_exact_bytes() {
        let f = Fixture::new();
        assert_eq!(read_config(&f.home()).unwrap(), None);
        f.initialize();
        assert_eq!(std::fs::metadata(f.config()).unwrap().mode() & 0o777, 0o600);
        assert!(matches!(
            initialize_config(&f.home(), SECOND).unwrap(),
            Initialization::Existing(raw) if raw == FIRST
        ));
        let path = f.config();
        let original_inode = std::fs::metadata(&path).unwrap().ino();
        compare_and_replace_config(&f.home(), FIRST, FIRST).unwrap();
        assert_eq!(std::fs::metadata(&path).unwrap().ino(), original_inode);

        let same_toml_different_bytes = FIRST.replace("\r\n", "\n");
        std::fs::write(&path, &same_toml_different_bytes).unwrap();
        assert!(compare_and_replace_config(&f.home(), FIRST, SECOND).is_err());
        assert_eq!(
            std::fs::read_to_string(&path).unwrap(),
            same_toml_different_bytes
        );
        assert_eq!(
            std::fs::read_dir(path.parent().unwrap()).unwrap().count(),
            2
        );

        compare_and_replace_config(&f.home(), &same_toml_different_bytes, SECOND).unwrap();
        assert_eq!(read_config(&f.home()).unwrap().as_deref(), Some(SECOND));
        assert_ne!(std::fs::metadata(&path).unwrap().ino(), original_inode);
    }

    #[test]
    fn reads_enforce_size_and_utf8_and_reject_nonregular_descriptors() {
        let f = Fixture::new();
        let over = "a".repeat(MAX_BYTES + 1);
        assert!(initialize_config(&f.home(), &over).is_err());
        assert!(!f.home().exists());
        f.initialize();
        let path = f.config();
        let exact = "x".repeat(MAX_BYTES);
        std::fs::write(&path, &exact).unwrap();
        assert_eq!(
            read_config(&f.home()).unwrap().as_deref(),
            Some(exact.as_str())
        );

        std::fs::write(&path, over).unwrap();
        assert!(
            read_config(&f.home())
                .unwrap_err()
                .to_string()
                .contains("exceeds")
        );

        std::fs::write(&path, [0xff]).unwrap();
        assert!(
            read_config(&f.home())
                .unwrap_err()
                .to_string()
                .contains("UTF-8")
        );

        std::fs::remove_file(&path).unwrap();
        fs::mknodat(CWD, &path, fs::FileType::Fifo, FILE_MODE, 0).unwrap();
        assert!(read_config(&f.home()).is_err());
        assert!(initialize_config(&f.home(), SECOND).is_err());
    }

    #[test]
    fn refuses_symlinks_at_the_home_directory_configuration_file_and_lock() {
        let f = Fixture::new();
        let outside = f.0.join("outside");
        std::fs::create_dir(&outside).unwrap();
        symlink(&outside, f.home()).unwrap();
        assert!(read_config(&f.home()).is_err());
        assert!(initialize_config(&f.home(), FIRST).is_err());
        assert!(!outside.join(".config").exists());

        std::fs::remove_file(f.home()).unwrap();
        std::fs::create_dir(f.home()).unwrap();
        symlink(&outside, f.home().join(".config")).unwrap();
        assert!(initialize_config(&f.home(), FIRST).is_err());
        assert!(!outside.join("rustermux").exists());

        std::fs::remove_file(f.home().join(".config")).unwrap();
        f.initialize();
        let config = f.config();
        let external = outside.join("external.toml");
        std::fs::write(&external, FIRST).unwrap();
        std::fs::remove_file(&config).unwrap();
        symlink(&external, &config).unwrap();
        assert!(read_config(&f.home()).is_err());
        assert!(compare_and_replace_config(&f.home(), FIRST, SECOND).is_err());
        assert_eq!(std::fs::read_to_string(&external).unwrap(), FIRST);

        std::fs::remove_file(&config).unwrap();
        std::fs::write(&config, FIRST).unwrap();
        let lock_path = config.parent().unwrap().join(LOCK);
        std::fs::remove_file(&lock_path).unwrap();
        symlink(&external, &lock_path).unwrap();
        assert!(compare_and_replace_config(&f.home(), FIRST, SECOND).is_err());
        assert_eq!(std::fs::read_to_string(&config).unwrap(), FIRST);
    }

    #[test]
    fn checkpoint_refresh_never_restores_or_replaces_the_authoritative_file() {
        let f = Fixture::new();
        f.initialize();
        assert_eq!(read_checkpoint(&f.checkpoint()).unwrap(), None);
        write_checkpoint(&f.home(), &f.checkpoint(), FIRST).unwrap();
        assert_eq!(
            read_checkpoint(&f.checkpoint()).unwrap().as_deref(),
            Some(FIRST)
        );

        compare_and_replace_config(&f.home(), FIRST, SECOND).unwrap();
        write_checkpoint(&f.home(), &f.checkpoint(), SECOND).unwrap();
        assert!(write_checkpoint(&f.home(), &f.checkpoint(), FIRST).is_err());
        assert_eq!(
            read_checkpoint(&f.checkpoint()).unwrap().as_deref(),
            Some(SECOND)
        );

        std::fs::write(f.checkpoint(), [0xff]).unwrap();
        assert!(read_checkpoint(&f.checkpoint()).is_err());
        write_checkpoint(&f.home(), &f.checkpoint(), SECOND).unwrap();
        assert_eq!(
            read_checkpoint(&f.checkpoint()).unwrap().as_deref(),
            Some(SECOND)
        );

        std::fs::write(f.config(), "invalid = [").unwrap();
        assert_eq!(
            read_checkpoint(&f.checkpoint()).unwrap().as_deref(),
            Some(SECOND)
        );
        assert_eq!(
            read_config(&f.home()).unwrap().as_deref(),
            Some("invalid = [")
        );
    }

    #[test]
    fn validates_font_header_on_a_descriptor_within_real_home() {
        let f = Fixture::new();
        f.initialize();
        let fonts = f.home().join("fonts");
        std::fs::create_dir(&fonts).unwrap();
        let actual = fonts.join("my-font.ttf");
        std::fs::write(&actual, b"OTTOabcdefgh").unwrap();
        symlink(&actual, f.home().join("selected-font.ttf")).unwrap();
        assert_eq!(
            validate_font(&f.home(), "~/selected-font.ttf").unwrap(),
            actual.canonicalize().unwrap()
        );
        assert!(validate_font(&f.home(), "~/fonts/../fonts/my-font.ttf").is_ok());
        assert!(validate_font(&f.home(), actual.to_str().unwrap()).is_ok());

        let external = f.0.join("external.ttf");
        std::fs::write(&external, b"OTTOabcdefgh").unwrap();
        symlink(&external, fonts.join("external-font.ttf")).unwrap();
        assert!(validate_font(&f.home(), "fonts/external-font.ttf").is_err());
        assert!(validate_font(&f.home(), "../external.ttf").is_err());

        std::fs::write(&actual, b"X").unwrap();
        assert!(validate_font(&f.home(), "fonts/my-font.ttf").is_err());
        std::fs::write(&actual, b"BAD!abcdefgh").unwrap();
        assert!(validate_font(&f.home(), "fonts/my-font.ttf").is_err());
    }

    #[test]
    fn in_flight_writer_holds_a_posix_record_lock_visible_to_another_process() {
        const CHILD_LOCK: &str = "_RUSTERMUX_CONFIG_TEST_LOCK";
        if let Some(path) = std::env::var_os(CHILD_LOCK) {
            let lock = File::options().write(true).open(path).unwrap();
            // A flock(2) lock in the parent would not contend with this POSIX lock.
            assert!(matches!(
                fs::fcntl_lock(&lock, FlockOperation::NonBlockingLockExclusive),
                Err(Errno::ACCESS | Errno::AGAIN)
            ));
            return;
        }

        let f = Fixture::new();
        f.initialize();
        let directory = open_config_directory(&f.home(), false).unwrap();
        with_lock(&directory, |_| -> io::Result<()> {
            let report = Command::new(std::env::current_exe().unwrap())
                .args(["--exact", "persistence::tests::in_flight_writer_holds_a_posix_record_lock_visible_to_another_process"])
                .env(CHILD_LOCK, f.config().parent().unwrap().join(LOCK))
                .output()?;
            assert!(report.status.success(), "{}", String::from_utf8_lossy(&report.stdout));
            assert!(String::from_utf8_lossy(&report.stdout).contains("1 passed"));
            Ok(())
        })
        .unwrap();
    }
}
