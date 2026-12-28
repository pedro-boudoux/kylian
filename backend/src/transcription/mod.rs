mod cli;
pub mod live;
pub mod parakeet;
pub mod parakeet_cli;
mod parakeet_process;
pub mod vocabulary;
pub mod whisper_cli;

use async_trait::async_trait;

use crate::{
    audio::{pcm::SAMPLE_RATE, PreparedAudio},
    errors::TranscriptionError,
};

pub use live::LiveTranscription;
pub use parakeet::ParakeetTranscriptionEngine;
pub use parakeet_cli::ParakeetCliTranscriptionEngine;
pub use whisper_cli::WhisperCliTranscriptionEngine;

#[derive(Clone, Debug)]
pub struct TranscriptionResult {
    pub raw_text: String,
}

#[async_trait]
pub trait TranscriptionEngine: Send + Sync {
    async fn transcribe(
        &self,
        audio: &PreparedAudio,
        language: &str,
        vocabulary: &[String],
    ) -> Result<TranscriptionResult, TranscriptionError>;

    fn supports_language(&self, _language: &str) -> bool {
        true
    }

    /// Starts transcribing audio that is still being recorded, if the engine can and is free. This
    /// only saves time: when it is not available or fails, `transcribe` does the whole job.
    fn start_live(&self, _vocabulary: &[String]) -> Option<LiveTranscription> {
        None
    }

    /// Transcribes 16 kHz mono samples for clients that keep their own
    /// dictionary, so the backend's vocabulary is not applied. Engines that only
    /// read files get a request-scoped temporary WAV, removed when the call ends.
    async fn transcribe_samples(
        &self,
        samples: Vec<f32>,
        language: &str,
    ) -> Result<TranscriptionResult, TranscriptionError> {
        let audio = tokio::task::spawn_blocking(move || write_temporary_wav(&samples))
            .await
            .map_err(|_| TranscriptionError::Failed)??;
        self.transcribe(&audio, language, &[]).await
    }

    fn model_name(&self) -> String {
        "unknown".to_string()
    }
}

fn write_temporary_wav(samples: &[f32]) -> Result<PreparedAudio, TranscriptionError> {
    let temp_dir = tempfile::tempdir().map_err(|_| TranscriptionError::Failed)?;
    let wav_path = temp_dir.path().join("audio.wav");
    let spec = hound::WavSpec {
        channels: 1,
        sample_rate: SAMPLE_RATE,
        bits_per_sample: 16,
        sample_format: hound::SampleFormat::Int,
    };
    let mut writer =
        hound::WavWriter::create(&wav_path, spec).map_err(|_| TranscriptionError::Failed)?;
    for sample in samples {
        writer
            .write_sample((sample.clamp(-1.0, 1.0) * f32::from(i16::MAX)) as i16)
            .map_err(|_| TranscriptionError::Failed)?;
    }
    writer.finalize().map_err(|_| TranscriptionError::Failed)?;
    Ok(PreparedAudio { temp_dir, wav_path })
}
