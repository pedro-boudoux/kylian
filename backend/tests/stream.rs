use std::{
    io::Cursor,
    sync::{Arc, Mutex},
};

use async_trait::async_trait;
use futures_util::{SinkExt, StreamExt};
use local_dictation_backend::{
    audio::{AudioProcessor, PreparedAudio, UploadedAudio},
    build_router,
    config::AppConfig,
    errors::{AudioError, HistoryError, RewriteError, TranscriptionError},
    history::{
        ComposeErrorCode, ComposeOutcome, DeliveryOutcome, DictationJob, HistoryPage,
        HistoryRepository, HistoryResult,
    },
    rewrite::RewriteEngine,
    transcription::{
        live::{SpeechDecoder, Token},
        LiveTranscription, TranscriptionEngine, TranscriptionResult,
    },
    AppState,
};
use serde_json::{json, Value};
use tokio::{
    net::TcpListener,
    sync::{Notify, Semaphore},
};
use tokio_tungstenite::{
    connect_async,
    tungstenite::{
        client::IntoClientRequest,
        http::{header, StatusCode},
        Error as WsError, Message,
    },
};
use uuid::Uuid;

struct MockAudio {
    seen_wav_sizes: Mutex<Vec<u64>>,
}

impl MockAudio {
    fn new() -> Self {
        Self {
            seen_wav_sizes: Mutex::new(Vec::new()),
        }
    }
}

#[async_trait]
impl AudioProcessor for MockAudio {
    async fn prepare(&self, upload: UploadedAudio) -> Result<PreparedAudio, AudioError> {
        let reader =
            hound::WavReader::open(&upload.input_path).map_err(|_| AudioError::InvalidAudio)?;
        let spec = reader.spec();
        assert_eq!(spec.sample_rate, 16_000);
        assert_eq!(spec.channels, 1);
        assert_eq!(spec.bits_per_sample, 16);
        self.seen_wav_sizes.lock().unwrap().push(upload.size_bytes);
        let wav_path = upload.input_path;
        Ok(PreparedAudio {
            temp_dir: upload.temp_dir,
            wav_path,
        })
    }
}

struct MockDecoder;

#[async_trait]
impl SpeechDecoder for MockDecoder {
    fn warm_up(&self, _: usize) {}

    async fn decode(&self, samples: Vec<i16>) -> Result<Vec<Token>, TranscriptionError> {
        let words = if samples.len() > 24_000 {
            vec![
                Token {
                    text: " Hello".into(),
                    start_cs: 20,
                    end_cs: 50,
                    probability: 0.95,
                },
                Token {
                    text: " world".into(),
                    start_cs: 60,
                    end_cs: 90,
                    probability: 0.95,
                },
                Token {
                    text: " again".into(),
                    start_cs: 140,
                    end_cs: 180,
                    probability: 0.95,
                },
            ]
        } else {
            vec![
                Token {
                    text: " Hello".into(),
                    start_cs: 20,
                    end_cs: 50,
                    probability: 0.95,
                },
                Token {
                    text: " world".into(),
                    start_cs: 60,
                    end_cs: 90,
                    probability: 0.95,
                },
            ]
        };
        Ok(words)
    }
}

struct MockTranscription {
    live_enabled: bool,
}

#[async_trait]
impl TranscriptionEngine for MockTranscription {
    async fn transcribe(
        &self,
        _audio: &PreparedAudio,
        _language: &str,
        _vocabulary: &[String],
    ) -> Result<TranscriptionResult, TranscriptionError> {
        Ok(TranscriptionResult {
            raw_text: "Fallback Batch Transcript".to_string(),
        })
    }

    fn start_live(&self, _vocabulary: &[String]) -> Option<LiveTranscription> {
        self.live_enabled
            .then(|| LiveTranscription::start(Arc::new(MockDecoder), |text| text))
    }
}

struct MockRewrite;

#[async_trait]
impl RewriteEngine for MockRewrite {
    async fn rewrite(
        &self,
        raw_text: &str,
        _profile: local_dictation_backend::profiles::Profile,
    ) -> Result<String, RewriteError> {
        Ok(raw_text.to_string())
    }

    async fn compose(&self, text: &str) -> Result<String, RewriteError> {
        Ok(text.to_string())
    }
}

/// Reports when AI Compose starts, and never finishes it.
#[derive(Default)]
struct EndlessCompose {
    started: Notify,
}

#[async_trait]
impl RewriteEngine for EndlessCompose {
    async fn rewrite(
        &self,
        _raw_text: &str,
        _profile: local_dictation_backend::profiles::Profile,
    ) -> Result<String, RewriteError> {
        Err(RewriteError::Failed)
    }

    async fn compose(&self, _request: &str) -> Result<String, RewriteError> {
        self.started.notify_one();
        std::future::pending().await
    }
}

#[derive(Default)]
struct MemoryHistory {
    jobs: Mutex<Vec<DictationJob>>,
}

#[async_trait]
impl HistoryRepository for MemoryHistory {
    async fn insert(&self, job: &DictationJob) -> Result<(), HistoryError> {
        self.jobs.lock().unwrap().push(job.clone());
        Ok(())
    }

    async fn update_processing(&self, job: &DictationJob) -> Result<bool, HistoryError> {
        let mut jobs = self.jobs.lock().unwrap();
        if let Some(slot) = jobs.iter_mut().find(|existing| existing.id == job.id) {
            *slot = job.clone();
            return Ok(true);
        }
        Ok(false)
    }

    async fn update_delivery(
        &self,
        _id: Uuid,
        _outcome: DeliveryOutcome,
    ) -> Result<bool, HistoryError> {
        Ok(false)
    }

    async fn list(&self, _page: HistoryPage) -> Result<HistoryResult, HistoryError> {
        Ok(HistoryResult {
            items: Vec::new(),
            total: 0,
        })
    }

    async fn get(&self, _id: Uuid) -> Result<Option<DictationJob>, HistoryError> {
        Ok(None)
    }

    async fn list_versions(
        &self,
        _revision_group_id: Uuid,
    ) -> Result<Vec<DictationJob>, HistoryError> {
        Ok(Vec::new())
    }

    async fn delete(&self, id: Uuid) -> Result<bool, HistoryError> {
        let mut jobs = self.jobs.lock().unwrap();
        let before = jobs.len();
        jobs.retain(|job| job.id != id);
        Ok(jobs.len() < before)
    }

    async fn health(&self) -> Result<(), HistoryError> {
        Ok(())
    }
}

async fn spawn_server(
    config: AppConfig,
    live_enabled: bool,
) -> (String, Arc<MemoryHistory>, Arc<MockAudio>) {
    let history = Arc::new(MemoryHistory::default());
    let audio = Arc::new(MockAudio::new());
    let mut state = test_state(config, live_enabled);
    state.audio = audio.clone();
    state.history = history.clone();
    (serve(state).await, history, audio)
}

fn test_state(config: AppConfig, live_enabled: bool) -> AppState {
    AppState {
        processing_permits: Arc::new(Semaphore::new(config.server.max_concurrent_jobs)),
        config: Arc::new(config),
        audio: Arc::new(MockAudio::new()),
        transcription: Arc::new(MockTranscription { live_enabled }),
        rewrite: Arc::new(MockRewrite),
        vocabulary: None,
        history: Arc::new(MemoryHistory::default()),
        started_at: std::time::Instant::now(),
    }
}

/// Returns the URL of `/v1/dictate/stream`.
async fn serve(state: AppState) -> String {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, build_router(state)).await.unwrap();
    });
    format!("ws://{addr}/v1/dictate/stream")
}

fn pcm_bytes(samples: &[i16]) -> Vec<u8> {
    samples.iter().flat_map(|s| s.to_le_bytes()).collect()
}

/// Generates quiet noise, loud tone, then pause so live.rs detects speech and schedules a pass.
fn spoken_phrase_pcm() -> Vec<u8> {
    let mut samples = Vec::new();
    // 300 ms quiet floor
    samples.extend((0..4_800).map(|i| if i % 2 == 0 { 10 } else { -10 }));
    // 600 ms loud speech
    samples.extend((0..9_600).map(|i| if i % 2 == 0 { 12_000 } else { -12_000 }));
    // 300 ms pause (15 slices > PAUSE_SLICES = 8)
    samples.extend((0..4_800).map(|i| if i % 2 == 0 { 10 } else { -10 }));
    pcm_bytes(&samples)
}

async fn next_json(
    ws: &mut tokio_tungstenite::WebSocketStream<
        tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
    >,
) -> Value {
    while let Some(frame) = ws.next().await {
        match frame.unwrap() {
            Message::Text(text) => return serde_json::from_str(&text).unwrap(),
            Message::Ping(_) | Message::Pong(_) => continue,
            other => panic!("unexpected websocket frame: {other:?}"),
        }
    }
    panic!("websocket closed before expected JSON frame");
}

#[tokio::test]
async fn streams_partial_previews_before_stop_and_persists_final_result() {
    let (url, history, _) = spawn_server(AppConfig::default(), true).await;
    let (mut ws, _) = connect_async(&url).await.unwrap();

    ws.send(Message::Text(
        json!({
            "type": "start",
            "profile": "very_casual",
            "client_metadata": { "name": "Kylian Linux", "platform": "linux" }
        })
        .to_string(),
    ))
    .await
    .unwrap();

    let ready = next_json(&mut ws).await;
    assert_eq!(ready, json!({ "type": "ready", "live_preview": true }));

    // Send speech + pause and expect a partial preview BEFORE sending stop.
    ws.send(Message::Binary(spoken_phrase_pcm())).await.unwrap();
    let partial = tokio::time::timeout(std::time::Duration::from_secs(3), next_json(&mut ws))
        .await
        .expect("expected live partial preview before stop");
    assert_eq!(partial["type"], "partial");
    assert_eq!(partial["text"], "Hello world");

    ws.send(Message::Text(json!({ "type": "stop" }).to_string()))
        .await
        .unwrap();

    let final_msg = next_json(&mut ws).await;
    assert_eq!(final_msg["type"], "final");
    assert_eq!(final_msg["dictation"]["raw_text"], "Hello world");
    assert_eq!(final_msg["dictation"]["final_text"], "hello world");
    assert_eq!(final_msg["dictation"]["cleanup_status"], "applied");
    assert_eq!(history.jobs.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn falls_back_to_batch_transcription_when_live_is_unavailable() {
    let (url, history, audio) = spawn_server(AppConfig::default(), false).await;
    let (mut ws, _) = connect_async(&url).await.unwrap();

    ws.send(Message::Text(json!({ "type": "start" }).to_string()))
        .await
        .unwrap();
    assert_eq!(
        next_json(&mut ws).await,
        json!({ "type": "ready", "live_preview": false })
    );

    // Send odd-length chunks to also exercise byte carry-over and even WAV truncation.
    let audio_bytes = spoken_phrase_pcm();
    ws.send(Message::Binary(audio_bytes[..101].to_vec()))
        .await
        .unwrap();
    ws.send(Message::Binary(audio_bytes[101..].to_vec()))
        .await
        .unwrap();
    ws.send(Message::Text(json!({ "type": "stop" }).to_string()))
        .await
        .unwrap();

    let final_msg = next_json(&mut ws).await;
    assert_eq!(final_msg["type"], "final");
    assert_eq!(
        final_msg["dictation"]["final_text"],
        "Fallback Batch Transcript"
    );
    assert_eq!(
        *audio.seen_wav_sizes.lock().unwrap(),
        vec![44 + audio_bytes.len() as u64]
    );
    assert_eq!(history.jobs.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn audio_that_arrives_after_stop_is_ignored() {
    let state = test_state(AppConfig::default(), false);
    // The backend can't finish until this is released.
    let busy = state.processing_permits.clone().acquire_owned().await;
    let (mut ws, _) = connect_async(serve(state).await).await.unwrap();
    for message in [
        Message::Text(json!({ "type": "start" }).to_string()),
        Message::Binary(spoken_phrase_pcm()),
        Message::Text(json!({ "type": "stop" }).to_string()),
        Message::Binary(spoken_phrase_pcm()),
        Message::Ping(b"late audio was read".to_vec()),
    ] {
        ws.send(message).await.unwrap();
    }
    assert_eq!(next_json(&mut ws).await["type"], "ready");
    let answer = ws.next().await.expect("the connection should stay open");
    assert_eq!(
        answer.unwrap(),
        Message::Pong(b"late audio was read".to_vec())
    );

    drop(busy);
    let final_msg = next_json(&mut ws).await;
    assert_eq!(final_msg["type"], "final");
    assert_eq!(
        final_msg["dictation"]["final_text"],
        "Fallback Batch Transcript"
    );
}

#[tokio::test]
async fn rejects_invalid_profile_immediately_on_start() {
    let (url, history, _) = spawn_server(AppConfig::default(), true).await;
    let (mut ws, _) = connect_async(&url).await.unwrap();

    ws.send(Message::Text(
        json!({ "type": "start", "profile": "nonexistent" }).to_string(),
    ))
    .await
    .unwrap();

    let msg = next_json(&mut ws).await;
    assert_eq!(msg["type"], "error");
    assert_eq!(msg["error"]["code"], "invalid_profile");
    assert!(history.jobs.lock().unwrap().is_empty());
}

#[tokio::test]
async fn rejects_cross_origin_upgrade_and_allows_same_origin() {
    let (url, _, _) = spawn_server(AppConfig::default(), true).await;

    let mut evil = url.as_str().into_client_request().unwrap();
    evil.headers_mut()
        .insert(header::ORIGIN, "https://evil.example".parse().unwrap());
    let err = connect_async(evil).await.unwrap_err();
    match err {
        WsError::Http(response) => assert_eq!(response.status(), StatusCode::FORBIDDEN),
        other => panic!("expected 403 HTTP error, got {other:?}"),
    }

    let authority = url
        .strip_prefix("ws://")
        .unwrap()
        .split('/')
        .next()
        .unwrap();
    let mut same = url.as_str().into_client_request().unwrap();
    same.headers_mut().insert(
        header::ORIGIN,
        format!("http://{authority}").parse().unwrap(),
    );
    let (mut ws, _) = connect_async(same).await.unwrap();
    ws.send(Message::Text(json!({ "type": "cancel" }).to_string()))
        .await
        .unwrap();
}

#[tokio::test]
async fn cancel_or_disconnect_before_stop_leaves_no_history() {
    let (url, history, _) = spawn_server(AppConfig::default(), true).await;
    let (mut ws, _) = connect_async(&url).await.unwrap();
    ws.send(Message::Text(json!({ "type": "start" }).to_string()))
        .await
        .unwrap();
    let _ = next_json(&mut ws).await;
    ws.send(Message::Binary(spoken_phrase_pcm())).await.unwrap();
    ws.close(None).await.unwrap();
    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    assert!(history.jobs.lock().unwrap().is_empty());
}

#[tokio::test]
async fn rejects_audio_exceeding_configured_duration_limit() {
    let mut config = AppConfig::default();
    config.server.max_audio_duration_seconds = 1;
    let (url, history, _) = spawn_server(config, false).await;
    let (mut ws, _) = connect_async(&url).await.unwrap();
    ws.send(Message::Text(json!({ "type": "start" }).to_string()))
        .await
        .unwrap();
    let _ = next_json(&mut ws).await;

    // 1.2 seconds of 16 kHz mono s16le PCM exceeds the 1s limit.
    ws.send(Message::Binary(vec![0_u8; 38_400])).await.unwrap();
    let msg = next_json(&mut ws).await;
    assert_eq!(msg["type"], "error");
    assert_eq!(msg["error"]["code"], "audio_too_long");
    assert!(history.jobs.lock().unwrap().is_empty());
}

/// A backend whose AI Compose never finishes.
async fn serve_endless_compose() -> (String, Arc<MemoryHistory>, Arc<EndlessCompose>) {
    let history = Arc::new(MemoryHistory::default());
    let rewrite = Arc::new(EndlessCompose::default());
    let mut state = test_state(AppConfig::default(), false);
    state.history = history.clone();
    state.rewrite = rewrite.clone();
    (serve(state).await, history, rewrite)
}

async fn eventually(what: &str, done: impl Fn() -> bool) {
    for _ in 0..200 {
        if done() {
            return;
        }
        tokio::time::sleep(std::time::Duration::from_millis(10)).await;
    }
    panic!("{what}");
}

#[tokio::test]
async fn cancel_or_disconnect_during_ai_compose_leaves_no_history() {
    for cancel in [true, false] {
        let (url, history, rewrite) = serve_endless_compose().await;
        let (mut ws, _) = connect_async(&url).await.unwrap();
        for message in [
            Message::Text(json!({ "type": "start", "mode": "ai_compose" }).to_string()),
            Message::Binary(spoken_phrase_pcm()),
            Message::Text(json!({ "type": "stop" }).to_string()),
        ] {
            ws.send(message).await.unwrap();
        }
        rewrite.started.notified().await;
        assert_eq!(history.jobs.lock().unwrap().len(), 1);

        if cancel {
            ws.send(Message::Text(json!({ "type": "cancel" }).to_string()))
                .await
                .unwrap();
        } else {
            drop(ws);
        }
        eventually("the history entry should be gone", || {
            history.jobs.lock().unwrap().is_empty()
        })
        .await;
    }
}

/// `POST /v1/dictate` can't tell a user who cancels from a connection that fails, so it keeps the
/// transcript.
#[tokio::test]
async fn a_lost_upload_client_during_ai_compose_leaves_a_failed_job_with_its_transcript() {
    let (url, history, rewrite) = serve_endless_compose().await;
    let url = url
        .replace("ws://", "http://")
        .replace("/v1/dictate/stream", "/v1/dictate");
    let mut wav = Cursor::new(Vec::new());
    let spec = hound::WavSpec {
        channels: 1,
        sample_rate: 16_000,
        bits_per_sample: 16,
        sample_format: hound::SampleFormat::Int,
    };
    hound::WavWriter::new(&mut wav, spec)
        .unwrap()
        .finalize()
        .unwrap();
    let mut body = b"--b\r\nContent-Disposition: form-data; name=\"mode\"\r\n\r\nai_compose\r\n--b\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"a.wav\"\r\nContent-Type: audio/wav\r\n\r\n".to_vec();
    body.extend(wav.into_inner());
    body.extend(b"\r\n--b--\r\n");
    let request = tokio::spawn(
        reqwest::Client::new()
            .post(url)
            .header("Content-Type", "multipart/form-data; boundary=b")
            .body(body)
            .send(),
    );
    rewrite.started.notified().await;
    assert_eq!(
        history.jobs.lock().unwrap()[0].compose,
        Some(ComposeOutcome::Pending)
    );

    request.abort();
    eventually("the job should be marked as failed", || {
        history.jobs.lock().unwrap()[0].compose
            == Some(ComposeOutcome::Failed(ComposeErrorCode::ComposeFailed))
    })
    .await;
    assert_eq!(
        history.jobs.lock().unwrap()[0].raw_text,
        "Fallback Batch Transcript"
    );
}
