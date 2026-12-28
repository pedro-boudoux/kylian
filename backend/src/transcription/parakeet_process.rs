//! Keeps one `parakeet-cli` running for several recordings.
//!
//! Loading the model takes as much energy as listening to a second or two of speech, but the program
//! has no way to wait for more work. It does take a list of files, though, and opens one after the
//! other. So every recording after the first has a named pipe before it in that list, as a gate:
//! reading from the pipe blocks until the server closes it. The program then reports the pipe as an
//! unreadable file and goes on to the recording, which has been written in the meantime.

use std::{io, path::PathBuf, process::Stdio, sync::Arc, time::Duration};

use tempfile::TempDir;
use tokio::{
    io::{AsyncBufRead, AsyncBufReadExt, AsyncWriteExt, BufReader},
    process::{Child, ChildStderr, ChildStdin, Command},
};

use crate::transcription::live::Token;

/// More than a long dictation needs. After that many, the next process takes over.
const MAX_RECORDINGS: usize = 500;
const GATE: &str = "gate-";

/// A process that loads the model as soon as it starts. Dropping it stops it.
pub(super) struct Process {
    #[allow(dead_code, reason = "stops the process when dropped")]
    child: Running,
    input: Option<ChildStdin>,
    output: BufReader<ChildStderr>,
    /// Without gates, the process ends after the first recording.
    gates: Option<Gates>,
    available: Option<Arc<()>>,
}

impl Process {
    /// `command` has everything but the files. The process holds on to `available` for as long as it
    /// can take another recording, even while it is busy.
    pub(super) fn start(mut command: Command, available: Arc<()>) -> io::Result<Self> {
        let gates = Gates::new().ok();
        let mut child = command
            .args(["--file", "-"])
            .args(gates.iter().flat_map(Gates::files))
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::piped())
            .spawn()?;
        let output = child.stderr.take().ok_or(io::ErrorKind::BrokenPipe)?;
        Ok(Self {
            input: child.stdin.take(),
            output: BufReader::new(output),
            available: gates.is_some().then_some(available),
            gates,
            child: Running(Some(child)),
        })
    }

    /// Whether it can take another recording.
    pub(super) fn is_available(&self) -> bool {
        self.available.is_some()
    }

    pub(super) async fn transcribe(&mut self, wav: Vec<u8>) -> io::Result<Vec<Token>> {
        let send = async {
            match (self.input.take(), &mut self.gates) {
                (Some(mut input), _) => input.write_all(&wav).await,
                (None, Some(gates)) => gates.open(wav).await,
                (None, None) => Err(io::ErrorKind::BrokenPipe.into()),
            }
        };
        let ((), tokens) = tokio::try_join!(send, read_report(&mut self.output))?;
        let waits = match &mut self.gates {
            Some(gates) => gates.close().await.is_ok(),
            None => false,
        };
        if !waits {
            self.available = None;
        }
        Ok(tokens)
    }
}

/// Collects the exit status right away. `kill_on_drop` alone can leave the process as a zombie until
/// the server next starts one.
struct Running(Option<Child>);

impl Drop for Running {
    fn drop(&mut self) {
        let Some(mut child) = self.0.take().filter(|child| child.id().is_some()) else {
            return;
        };
        let _ = child.start_kill();
        if let Ok(runtime) = tokio::runtime::Handle::try_current() {
            runtime.spawn(async move { child.wait().await });
        }
    }
}

/// The gates of one process, and the recordings behind them.
struct Gates {
    directory: Arc<TempDir>,
    /// The gate the process gets to next, or waits at.
    next: usize,
    /// The process waits as long as this is open.
    closed: Option<named_pipe::Writer>,
}

impl Gates {
    fn new() -> io::Result<Self> {
        let gates = Self {
            directory: Arc::new(tempfile::tempdir()?),
            next: 1,
            closed: None,
        };
        named_pipe::create(&gates.gate(1))?;
        Ok(gates)
    }

    fn gate(&self, number: usize) -> PathBuf {
        self.directory.path().join(format!("{GATE}{number}"))
    }

    fn recording(&self, number: usize) -> PathBuf {
        self.directory.path().join(format!("{number}.wav"))
    }

    fn files(&self) -> impl Iterator<Item = PathBuf> + '_ {
        (1..=MAX_RECORDINGS).flat_map(|number| [self.gate(number), self.recording(number)])
    }

    /// Lets the process go on to a recording.
    async fn open(&mut self, wav: Vec<u8>) -> io::Result<()> {
        let gate = self.closed.take().ok_or(io::ErrorKind::BrokenPipe)?;
        let recording = self.recording(self.next);
        let directory = self.directory.clone();
        tokio::task::spawn_blocking(move || {
            let written = std::fs::write(recording, wav);
            // If the dictation was cancelled meanwhile, this deletes the recording.
            drop(directory);
            written
        })
        .await??;
        self.next += 1;
        named_pipe::create(&self.gate(self.next))?;
        drop(gate);
        Ok(())
    }

    /// Call once the process has reported on a recording, so that it waits for the next one.
    async fn close(&mut self) -> io::Result<()> {
        if self.next > 1 {
            tokio::fs::remove_file(self.recording(self.next - 1)).await?;
        }
        if self.next > MAX_RECORDINGS {
            return Err(io::ErrorKind::BrokenPipe.into());
        }
        let path = self.gate(self.next);
        let mut attempts = 0;
        let gate = loop {
            // Fails until the process has opened its side, which it does right after the report.
            match named_pipe::open(&path) {
                Ok(gate) => break gate,
                Err(error) if attempts == 100 => return Err(error),
                Err(_) => attempts += 1,
            }
            tokio::time::sleep(Duration::from_millis(1)).await;
        };
        // The process tries to open an unreadable file several times. Without this, it would wait
        // again each time, and would never end if the server is killed.
        tokio::fs::remove_file(path).await?;
        self.closed = Some(gate);
        Ok(())
    }
}

#[cfg(unix)]
mod named_pipe {
    use std::{ffi::CString, io, os::unix::ffi::OsStrExt, path::Path};

    use tokio::net::unix::pipe;

    pub type Writer = pipe::Sender;

    pub fn create(path: &Path) -> io::Result<()> {
        let path = CString::new(path.as_os_str().as_bytes())?;
        // SAFETY: `path` is a valid C string for the whole call.
        match unsafe { libc::mkfifo(path.as_ptr(), 0o600) } {
            0 => Ok(()),
            _ => Err(io::Error::last_os_error()),
        }
    }

    /// Fails if nothing has opened the pipe for reading.
    pub fn open(path: &Path) -> io::Result<Writer> {
        pipe::OpenOptions::new().open_sender(path)
    }
}

/// Elsewhere, every recording gets a process of its own.
#[cfg(not(unix))]
mod named_pipe {
    use std::{io, path::Path};

    pub type Writer = ();

    pub fn create(_: &Path) -> io::Result<()> {
        Err(io::ErrorKind::Unsupported.into())
    }

    pub fn open(_: &Path) -> io::Result<Writer> {
        Err(io::ErrorKind::Unsupported.into())
    }
}

async fn read_report(output: &mut (impl AsyncBufRead + Unpin)) -> io::Result<Vec<Token>> {
    let mut report = Report::default();
    let mut line = Vec::new();
    while !report.is_complete() {
        line.clear();
        if output.read_until(b'\n', &mut line).await? == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        let line = String::from_utf8_lossy(&line);
        report
            .read(line.trim_end())
            .ok_or(io::ErrorKind::InvalidData)?;
    }
    Ok(report.tokens)
}

/// What `--print-segments` lists, with one token per line:
/// `  [ 0] id= 1976 frame=  3 … t0=  24 t1=  56 word_start=true "▁And"`
#[derive(Default)]
struct Report {
    missing_segments: Option<usize>,
    missing_tokens: usize,
    tokens: Vec<Token>,
}

impl Report {
    /// Silence is a complete report without tokens.
    fn is_complete(&self) -> bool {
        self.missing_segments == Some(0) && self.missing_tokens == 0
    }

    /// Returns `None` if the line cannot be part of a report, which must not be mistaken for silence.
    fn read(&mut self, line: &str) -> Option<()> {
        if line.starts_with("error:") && !line.contains(GATE) {
            return None;
        }
        let Some(missing_segments) = &mut self.missing_segments else {
            if let Some(count) = line.strip_prefix("Segments (") {
                self.missing_segments = Some(count.split_once("):")?.0.parse().ok()?);
            }
            return Some(());
        };
        if let Some(count) = line.strip_prefix("Tokens [") {
            *missing_segments = missing_segments.checked_sub(1)?;
            self.missing_tokens += count.split_once(']')?.0.parse::<usize>().ok()?;
        } else if line.trim_start().starts_with('[') {
            self.missing_tokens = self.missing_tokens.checked_sub(1)?;
            self.tokens.push(parse_token(line)?);
        }
        Some(())
    }
}

fn parse_token(line: &str) -> Option<Token> {
    let number = |name: &str| {
        let (_, value) = line.split_once(name)?;
        value.split_whitespace().next()
    };
    let (_, flag_and_text) = line.split_once(" word_start=")?;
    let (_, text) = flag_and_text.split_once('"')?;
    Some(Token {
        text: text.strip_suffix('"')?.replace('▁', " "),
        start_cs: number(" t0=")?.parse().ok()?,
        end_cs: number(" t1=")?.parse().ok()?,
        probability: number(" p=")?.parse().ok()?,
    })
}

#[cfg(test)]
mod tests {
    use super::{read_report, Process, Token};

    async fn read(report: &str) -> Option<Vec<Token>> {
        read_report(&mut report.as_bytes()).await.ok()
    }

    #[tokio::test]
    async fn reads_the_text_and_times_from_a_report() {
        let report = concat!(
            "read_audio_data: read 153912 bytes from stdin\n\nSegments (1):\n",
            "Segment 0: [0 -> 481] \"¿Qué \"tal\"?\"\nTokens [2]:\n",
            "  [ 0] id= 5058 frame=  1 p=0.7769 t0=   8 t1=  16 word_start=true \"▁¿Qué\"\n",
            "  [ 1] id=    7 frame=  4 p=0.9999 t0=  32 t1=  40 word_start=false \"\"\"\n",
        );
        let tokens = read(report).await.unwrap();
        assert_eq!(tokens.len(), 2);
        assert_eq!(
            (
                tokens[0].text.as_str(),
                tokens[0].start_cs,
                tokens[0].end_cs,
                tokens[0].probability
            ),
            (" ¿Qué", 8, 16, 0.7769)
        );
        assert_eq!(tokens[1].text, "\"");
        // Silence is an empty report. Anything unexpected is a failure, not silence.
        assert_eq!(read("\nSegments (0):\n").await.unwrap(), []);
        let broken = [
            "error: failed to load Parakeet model\n",
            "error: failed to process audio file '2.wav'\n\nSegments (0):\n",
            &report.replace("t1=", "end="),
            &report.replace("Tokens [2]", "Tokens [3]"),
            report.split("Tokens").next().unwrap(),
            "\nSegments (1):\nTokens [0",
        ];
        for report in broken {
            assert!(read(report).await.is_none(), "{report}");
        }
        // The process always reports the gate it was held at as unreadable.
        let after_gate = format!("error: failed to read audio file '/tmp/x/gate-1'\n{report}");
        assert_eq!(read(&after_gate).await.unwrap(), tokens);
    }

    /// Stands in for `parakeet-cli`. It "hears" its own process number and the text it is given, and
    /// tries to open an unreadable file twice.
    #[cfg(unix)]
    fn fake(directory: &std::path::Path) -> tokio::process::Command {
        use std::os::unix::fs::PermissionsExt;
        let path = directory.join("fake-cli");
        let script = r#"#!/bin/sh
shift
heard=$(cat)
while :; do
  if [ -n "$heard" ]; then
    printf '\nSegments (1):\nSegment 0: [0 -> 1] ""\nTokens [1]:\n' >&2
    printf '  [ 0] p=1.0 t0= 0 t1= 1 word_start=true "%s %s"\n' $$ "$heard" >&2
  else
    echo "error: failed to read audio file '$1'" >&2
  fi
  shift
  [ $# -gt 0 ] || exit 0
  heard=$(cat "$1" 2>/dev/null)
  [ -n "$heard" ] || heard=$(cat "$1" 2>/dev/null)
done
"#;
        std::fs::write(&path, script).unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o700)).unwrap();
        tokio::process::Command::new(path)
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn one_process_listens_to_several_recordings() {
        let directory = tempfile::tempdir().unwrap();
        let available = std::sync::Arc::new(());
        let mut process = Process::start(fake(directory.path()), available.clone()).unwrap();
        let mut heard = Vec::new();
        for recording in ["one", "two", "three"] {
            let tokens = process.transcribe(recording.into()).await.unwrap();
            heard.push(tokens[0].text.clone());
            assert!(process.is_available());
        }
        let (id, _) = heard[0].split_once(' ').unwrap();
        assert_eq!(
            heard,
            ["one", "two", "three"].map(|text| format!("{id} {text}"))
        );

        // Between recordings, neither sound nor a gate the process could get stuck at is left.
        let files = process.gates.as_ref().unwrap().directory.path().to_owned();
        assert_eq!(std::fs::read_dir(&files).unwrap().count(), 0);

        // It counts as available until it is dropped, which ends it and deletes everything.
        assert_eq!(std::sync::Arc::strong_count(&available), 2);
        drop(process);
        assert_eq!(std::sync::Arc::strong_count(&available), 1);
        assert!(!files.exists());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn a_process_ends_by_itself_when_nothing_holds_its_gate() {
        let directory = tempfile::tempdir().unwrap();
        let mut process = Process::start(fake(directory.path()), Default::default()).unwrap();
        process.transcribe("one".into()).await.unwrap();
        // What the system does if the server is killed.
        process.gates.as_mut().unwrap().closed = None;
        let mut child = process.child.0.take().unwrap();
        let ended = tokio::time::timeout(std::time::Duration::from_secs(20), child.wait()).await;
        assert!(ended.unwrap().unwrap().success());
    }
}
