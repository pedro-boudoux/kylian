use std::{
    collections::VecDeque,
    io,
    path::Path,
    sync::{Arc, Mutex, MutexGuard, PoisonError},
    time::Duration,
};

use async_trait::async_trait;
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

use crate::{
    audio::PreparedAudio,
    config::TranscriptionConfig,
    errors::TranscriptionError,
    transcription::{
        cli,
        live::{SpeechDecoder, Token},
        parakeet_process::Process,
        vocabulary::apply_vocabulary,
        LiveTranscription, TranscriptionEngine, TranscriptionResult,
    },
};

/// The languages Parakeet TDT 0.6B v3 was trained on. The model detects which one is spoken and
/// has no way to be told, so a request for any other language must fail instead of returning noise.
const LANGUAGES: [&str; 25] = [
    "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hr", "hu", "it", "lt", "lv", "mt",
    "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "uk",
];

pub fn supports_language(language: &str) -> bool {
    language == "auto" || LANGUAGES.contains(&language)
}

/// Runs whisper.cpp's `parakeet-cli`. Unlike Whisper, which always processes a 30-second window,
/// Parakeet's work scales with the length of the recording, so short dictations return much sooner.
#[derive(Clone)]
pub struct ParakeetCliTranscriptionEngine {
    config: TranscriptionConfig,
    live_slot: Arc<Semaphore>,
}

impl ParakeetCliTranscriptionEngine {
    pub fn new(config: TranscriptionConfig) -> Self {
        Self {
            config,
            live_slot: Arc::new(Semaphore::new(1)),
        }
    }

    pub fn command_args(&self, wav_path: &Path, output_prefix: &Path) -> Vec<String> {
        vec![
            "--model".to_string(),
            self.config.model_path.clone(),
            "--file".to_string(),
            wav_path.to_string_lossy().into_owned(),
            "--output-txt".to_string(),
            "--output-file".to_string(),
            output_prefix.to_string_lossy().into_owned(),
            "--no-prints".to_string(),
        ]
    }
}

#[async_trait]
impl TranscriptionEngine for ParakeetCliTranscriptionEngine {
    async fn transcribe(
        &self,
        audio: &PreparedAudio,
        language: &str,
        vocabulary: &[String],
    ) -> Result<TranscriptionResult, TranscriptionError> {
        if !self.supports_language(language) {
            return Err(TranscriptionError::InvalidLanguage);
        }
        let output_prefix = audio.temp_dir.path().join("transcript");
        let args = self.command_args(&audio.wav_path, &output_prefix);
        let raw_text = cli::run(&self.config, args, &output_prefix).await?;
        let raw_text = apply_vocabulary(&raw_text, vocabulary);
        Ok(TranscriptionResult { raw_text })
    }

    fn supports_language(&self, language: &str) -> bool {
        supports_language(language)
    }

    fn model_name(&self) -> String {
        cli::model_name(&self.config)
    }

    fn start_live(&self, vocabulary: &[String]) -> Option<LiveTranscription> {
        let slot = self.live_slot.clone().try_acquire_owned().ok()?;
        let decoder = WarmParakeet {
            config: self.config.clone(),
            idle: Mutex::default(),
            available: Arc::default(),
            _slot: slot,
        };
        let vocabulary = vocabulary.to_vec();
        Some(LiveTranscription::start(Arc::new(decoder), move |text| {
            apply_vocabulary(&text, &vocabulary)
        }))
    }
}

/// Gives the passes of one dictation to as few processes as possible.
struct WarmParakeet {
    config: TranscriptionConfig,
    /// The one that has been ready for the longest time comes first.
    idle: Mutex<VecDeque<Process>>,
    /// Every process that can take another pass has a clone, idle or not.
    available: Arc<()>,
    _slot: OwnedSemaphorePermit,
}

impl WarmParakeet {
    fn start(&self) -> io::Result<Process> {
        let mut command = cli::command(&self.config);
        command
            .args(["--model", &self.config.model_path])
            .args(["--print-segments", "--no-prints"]);
        Process::start(command, self.available.clone())
    }

    fn idle(&self) -> MutexGuard<'_, VecDeque<Process>> {
        self.idle.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[async_trait]
impl SpeechDecoder for WarmParakeet {
    fn warm_up(&self, count: usize) {
        let available = Arc::strong_count(&self.available) - 1;
        for _ in available..count {
            // If it fails here, it fails again in `decode`, which reports it.
            if let Ok(process) = self.start() {
                self.idle().push_back(process);
            }
        }
    }

    async fn decode(&self, samples: Vec<i16>) -> Result<Vec<Token>, TranscriptionError> {
        let ready = self.idle().pop_front();
        let mut process = match ready {
            Some(process) => process,
            None => self
                .start()
                .map_err(|_| TranscriptionError::BinaryMissing)?,
        };
        let timeout = Duration::from_secs(self.config.timeout_seconds);
        let tokens = tokio::time::timeout(timeout, process.transcribe(wav(&samples)))
            .await
            .map_err(|_| TranscriptionError::Timeout(timeout))?
            .map_err(|_| TranscriptionError::Failed)?;
        if process.is_available() {
            self.idle().push_front(process);
        }
        Ok(tokens)
    }
}

/// A complete 16 kHz mono 16-bit WAV file.
fn wav(samples: &[i16]) -> Vec<u8> {
    let size = samples.len() as u32 * 2;
    let mut wav = Vec::with_capacity(44 + samples.len() * 2);
    wav.extend(b"RIFF");
    wav.extend((36 + size).to_le_bytes());
    wav.extend(b"WAVEfmt \x10\0\0\0\x01\0\x01\0");
    wav.extend(16_000_u32.to_le_bytes());
    wav.extend(32_000_u32.to_le_bytes());
    wav.extend(b"\x02\0\x10\0data");
    wav.extend(size.to_le_bytes());
    wav.extend(samples.iter().flat_map(|sample| sample.to_le_bytes()));
    wav
}

#[cfg(test)]
mod tests {
    use super::ParakeetCliTranscriptionEngine;
    use crate::{
        audio::PreparedAudio, config::TranscriptionConfig, errors::TranscriptionError,
        transcription::TranscriptionEngine,
    };

    #[tokio::test]
    async fn refuses_languages_the_model_does_not_know() {
        let temp_dir = tempfile::tempdir().unwrap();
        let audio = PreparedAudio {
            wav_path: temp_dir.path().join("prepared.wav"),
            temp_dir,
        };
        let engine = ParakeetCliTranscriptionEngine::new(TranscriptionConfig::default());
        assert!(matches!(
            engine.transcribe(&audio, "ja", &[]).await,
            Err(TranscriptionError::InvalidLanguage)
        ));
    }
}
