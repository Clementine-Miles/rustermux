//! Validated, stateless configuration transactions. Publication belongs to the caller.

use crate::document::Document;
use crate::persistence::{self, Initialization};
use crate::schema::{self, ConfigValue, Snapshot};
use std::fmt;
use std::io;
use std::path::Path;

const BUNDLE_WARNING: &str = "Bundled configuration unavailable; using compiled schema defaults.";

#[derive(Debug)]
pub enum Error {
    Missing,
    Io(io::Error),
    Invalid(String),
}

impl fmt::Display for Error {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Missing => formatter.write_str("Configuration file is absent."),
            Self::Io(error) => error.fmt(formatter),
            Self::Invalid(message) => formatter.write_str(message),
        }
    }
}

impl std::error::Error for Error {}

impl From<io::Error> for Error {
    fn from(error: io::Error) -> Self {
        Self::Io(error)
    }
}

fn parse(source: &str) -> Result<Document, Error> {
    Document::parse(source).map_err(Error::Invalid)
}

fn checked(home: &Path, document: Document) -> Result<Document, Error> {
    let Some(ConfigValue::String(family)) = document.snapshot.get("fonts.family") else {
        return Err(Error::Invalid("Missing compiled font family.".into()));
    };
    if family == "custom" {
        let Some(ConfigValue::String(path)) = document.snapshot.get("fonts.custom-path") else {
            return Err(Error::Invalid("Missing compiled font path.".into()));
        };
        persistence::validate_font(home, path)?;
    }
    Ok(document)
}

fn required_home(home: &Path) -> Result<(), Error> {
    if home.is_absolute() {
        Ok(())
    } else {
        Err(Error::Invalid(
            "Configuration home must be an absolute path.".into(),
        ))
    }
}

pub fn load(home: &Path) -> Result<Document, Error> {
    required_home(home)?;
    let source = persistence::read_config(home)?.ok_or(Error::Missing)?;
    checked(home, parse(&source)?)
}

pub fn recover(home: &Path, checkpoint: &Path) -> Result<Document, Error> {
    required_home(home)?;
    required_home(checkpoint)?;
    let source = persistence::read_checkpoint(checkpoint)?.ok_or(Error::Missing)?;
    checked(home, parse(&source)?)
}

pub fn checkpoint(home: &Path, checkpoint: &Path, source: &str) -> Result<(), Error> {
    required_home(home)?;
    required_home(checkpoint)?;
    checked(home, parse(source)?)?;
    Ok(persistence::write_checkpoint(home, checkpoint, source)?)
}

pub struct Initialized {
    pub document: Document,
    pub created: bool,
}

pub fn initialize(
    home: &Path,
    bundle: Option<&str>,
    legacy: Snapshot,
) -> Result<Initialized, Error> {
    match load(home) {
        Ok(document) => {
            return Ok(Initialized {
                document,
                created: false,
            });
        }
        Err(Error::Missing) => {}
        Err(failure) => return Err(failure),
    }
    let template = bundle
        .and_then(|source| Document::parse(source).ok())
        .filter(|document| document.has_version() && document.snapshot == schema::defaults());
    let fallback = template.is_none();
    let mut document = match template {
        Some(document) => document,
        None => parse("version = 1\n")?,
    };
    if !legacy.is_empty() {
        document = document.apply_legacy(legacy).map_err(Error::Invalid)?;
    }
    let mut document = checked(home, document)?;
    match persistence::initialize_config(home, &document.source)? {
        Initialization::Existing(source) => Ok(Initialized {
            document: checked(home, parse(&source)?)?,
            created: false,
        }),
        Initialization::Installed => {
            if fallback {
                document.warnings.insert(0, BUNDLE_WARNING.into());
            }
            Ok(Initialized {
                document,
                created: true,
            })
        }
    }
}

pub fn edit(
    home: &Path,
    key: &str,
    expected: Option<ConfigValue>,
    value: ConfigValue,
) -> Result<Document, Error> {
    if key == "version" {
        return Err(Error::Invalid(
            "The configuration version is read-only.".into(),
        ));
    }
    required_home(home)?;
    let value = validate(key, value)?;
    match persistence::with_config_writer(home, |writer| {
        let before = checked(home, parse(&writer.read()?)?)?;
        if let Some(expected) = expected
            && before.snapshot.get(key) != Some(&expected)
        {
            return Err(Error::Invalid(format!(
                "{key} changed since this edit began. Reload and try again."
            )));
        }
        let after = checked(home, before.set(key, value).map_err(Error::Invalid)?)?;
        writer
            .compare_and_replace(&before.source, &after.source)
            .map_err(|failure| {
                if failure.kind() == io::ErrorKind::NotFound {
                    Error::Invalid("The file changed while saving. Reload it and try again.".into())
                } else {
                    Error::Io(failure)
                }
            })?;
        Ok(after)
    }) {
        Err(Error::Io(error)) if error.kind() == io::ErrorKind::NotFound => Err(Error::Missing),
        outcome => outcome,
    }
}

pub fn validate(key: &str, value: ConfigValue) -> Result<ConfigValue, Error> {
    schema::validate_value(key, value).ok_or_else(|| {
        // Only the schema's own key names may appear in diagnostics.
        if schema::paths().any(|path| path == key) {
            Error::Invalid(format!("Invalid value for {key}."))
        } else {
            Error::Invalid("Unknown configuration key.".into())
        }
    })
}
