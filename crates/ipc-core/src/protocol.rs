use std::io;

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub(crate) const MAX_REQUEST_BYTES: usize = 1024 * 1024;

/// Maximum number of bytes in each Activity Manager output stream.
pub const MAX_OUTPUT_BYTES: usize = 256 * 1024;

#[derive(Debug)]
pub(crate) enum RequestError {
    Io(io::Error),
    TooLong,
    InvalidUtf8(usize),
}

pub(crate) async fn read_request(
    reader: &mut (impl AsyncRead + Unpin),
) -> Result<String, RequestError> {
    let mut command = Vec::new();
    let mut scratch = [0; 4096];
    loop {
        let read = reader.read(&mut scratch).await.map_err(RequestError::Io)?;
        if read == 0 {
            break;
        }
        let chunk = &scratch[..read];
        let end = chunk.iter().position(|byte| *byte == 0).unwrap_or(read);
        if end > MAX_REQUEST_BYTES - command.len() {
            return Err(RequestError::TooLong);
        }
        command.extend_from_slice(&chunk[..end]);
        if end != read {
            break;
        }
    }
    String::from_utf8(command).map_err(|invalid| {
        let error = invalid.utf8_error();
        let length = error
            .error_len()
            .unwrap_or(invalid.as_bytes().len() - error.valid_up_to());
        RequestError::InvalidUtf8(length)
    })
}

/// Output already produced by the bounded Android dispatcher.
#[derive(Debug, Default, PartialEq, Eq)]
pub struct Reply {
    pub status: i32,
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
}

impl Reply {
    /// Creates a failed reply with an error message in stderr.
    pub fn failure(message: impl Into<Vec<u8>>) -> Self {
        Self {
            status: 1,
            stdout: Vec::new(),
            stderr: message.into(),
        }
    }

    pub(crate) async fn write_to(
        mut self,
        writer: &mut (impl AsyncWrite + Unpin),
    ) -> io::Result<()> {
        if self.stdout.len() > MAX_OUTPUT_BYTES || self.stderr.len() > MAX_OUTPUT_BYTES {
            self = Self::failure("Activity Manager output exceeded 256 KiB per stream");
        }
        let status = u8::try_from(self.status).unwrap_or(1).to_string();
        writer.write_all(status.as_bytes()).await?;
        writer.write_all(b"\0").await?;
        writer.write_all(&self.stdout).await?;
        writer.write_all(b"\0").await?;
        writer.write_all(&self.stderr).await?;
        writer.shutdown().await
    }
}
