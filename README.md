# Kylian

Kylian is a fast, private, local-first dictation product. The repository contains:

- a platform-neutral Rust backend in `backend/`;
- a native macOS client in `frontend/macos/`;
- an iOS app and keyboard in `frontend/ios/`, forked from [LocalWhisper](https://github.com/barronlroth/localwhisper);
- a Linux client for Wayland desktops in [`frontend/linux/`](frontend/linux/README.md);
- a native Android client in `frontend/android/`, described in [its own README](frontend/android/README.md).

The backend normalizes audio with FFmpeg, transcribes locally with whisper.cpp or Parakeet, applies deterministic Standard Dictation profile behavior, optionally runs AI features through local Ollama, and stores structured history in SQLite. Audio is never saved. The macOS client owns recording, the global shortcut, the floating status pill, text insertion, clipboard fallback, permissions, preferences, and menu-bar behavior.

The active product scope is [Milestone 2: AI Compose and History Regeneration](docs/milestones/02-ai-compose-and-history-regeneration.md). Hold Control + Option + Space for Standard Dictation, or Control + Option + Command + Space for AI Compose. Speak, release, and Kylian inserts the result at the original cursor. AI Compose treats the complete spoken request as one local composition input; history supports linked versions and explicit regeneration without automatic insertion.

Escape cancels an active recording, accidental presses shorter than about 200 milliseconds are ignored, and production UI does not expose a Record button. If direct insertion or paste fails, Kylian leaves the result on the clipboard as a recoverable delivery outcome.

## Current scope

Implemented for Standard Dictation:

- Axum/Tokio local HTTP service with versioned `/v1` APIs.
- FFmpeg audio validation and normalization.
- Local Whisper or Parakeet transcription with a personal vocabulary managed through the backend API.
- Local Standard Dictation profile behavior plus optional, recoverable Ollama AI features.
- Six backend-owned built-in profiles.
- SQLite processing and delivery history.
- Native macOS shortcuts for Standard Dictation and AI Compose, selectable microphone input, recording, overlay, insertion, clipboard fallback, menu bar, preferences, profiles, and responsive history UI.
- AI Compose with typed success/failure outcomes, raw-request recovery, local regeneration, built-in Standard profile selection, and linked history versions.
- Live transcription of a recording in progress, with previews in the Linux client and, when it transcribes on the phone, the Android app.
- Transcription on the iPhone itself, inside the keyboard, with no node or connection, and a choice of two speech models.
- Dictation on the iPhone in several languages, even in one sentence, and a dictionary that learns from your corrections.
- A full iOS keyboard with keys laid out like Apple's, and AI Compose on the phone or a computer.
- AI Compose in the Android app, on the phone with a downloaded model, or on your computer.
- Structured fatal errors and typed cleanup/delivery outcomes.
- A repository-root development launcher for the backend and macOS app.

Explicitly deferred:

- AI Edit Selection.
- Profile-specific shortcuts, custom profiles, and vocabulary screens in the macOS and Linux clients.
- Partial transcripts while speaking in the macOS and iOS clients, and in the Android app when it uses a computer.
- Native whisper bindings.
- Production backend bundling, automatic backend lifecycle management, model downloads outside the iOS and Android apps, and full onboarding.
- Windows and browser clients.
- Cloud services, accounts, sync, billing, and telemetry.
- Audio persistence.

## Run a transcription node

Your iPhone can [transcribe on its own](#transcribe-on-the-iphone), so a node is optional. It helps on older iPhones, and for AI Compose without Apple Intelligence.

A node is any computer that transcribes for your phone. It runs on the CPU, needs no GPU, and stores no audio or text.

| Model | Languages | Download | Memory | For |
| --- | --- | --- | --- | --- |
| `small` | English | 100 MB | 30 MB idle, up to 200 MB | Old laptops and home servers |
| `standard` | 25 European | 470 MB | 70 MB idle, up to 300 MB | Faster machines |

On Linux with Docker:

```bash
MODEL=small docker compose -f docker-compose.node.yml up -d --build
```

Building needs far more memory than running. On a small server, add
`BUILD_JOBS=2`, or build the `kylian-node:small` image on another computer, copy
it over with `docker save` and `docker load`, and start it with `--no-build`.
`MEMORY_LIMIT` caps the running node (default `1g`; `384m` is enough for `small`).
The weights stay on disk, and the system uses spare memory to read them faster.

Without Docker, on Linux or macOS with Rust installed:

```bash
export LOCAL_DICTATION_MODEL_DIR="$(scripts/download-speech-model.sh small)"
export LOCAL_DICTATION_TRANSCRIPTION_ENGINE=parakeet
export LOCAL_DICTATION_REWRITE_ENABLED=false LOCAL_DICTATION_HISTORY_ENABLED=false
cargo run --release --manifest-path backend/Cargo.toml
```

Then publish it to your tailnet, and only your tailnet:

```bash
tailscale serve --bg 8787
```

Anyone your tailnet lets reach that machine can use the node. Add the `https://` address it prints under Settings → Where to Transcribe in the iOS app. The LocalWhisper app works with it too.

You can add several nodes. The app uses the first one in your list that answers and knows [your languages](#languages), such as a MacBook when it is open and a home server otherwise. A `small` node only knows English, so it comes last if you also speak something else. If a node stops mid-dictation, the next one takes over with all the audio, so nothing needs repeating.

A node uses the [in-process form of Parakeet](#parakeet). `LOCAL_DICTATION_THREADS` sets how many CPU threads to use. By default it is up to four.

## Install the iOS app

You need Xcode, [XcodeGen](https://github.com/yonaskolb/XcodeGen), and an iPhone with Developer Mode on.

```bash
cp frontend/ios/Config/Local.xcconfig.example frontend/ios/Config/Local.xcconfig
# Set your Apple team ID and a bundle ID prefix in that file. A node's address is optional.
frontend/ios/deploy_iphone.sh
```

Open Kylian once and allow the microphone. Then add the keyboard in Settings → General → Keyboard → Keyboards and turn on Allow Full Access.

### Transcribe on the iPhone

**This iPhone** is first in Settings → Where to Transcribe. Your voice stays on the phone, and it works in airplane mode. Drag it below your computers to use it only when none of them answers, or turn it off.

Choose its model under Settings → Speech Model on iPhone:

| | Apple | Parakeet Ultra |
| --- | --- | --- |
| Languages | 24 on iOS 27, one at a time | 25 European, even mixed in one sentence |
| Download | From Apple, if iOS doesn't have it yet | 632 MB |
| Needs | iOS 26 and an iPhone 12 or later | iPhone 15 Pro, or any iPhone 16 or later |
| Five seconds of speech, on an iPhone 17 | About 0.1 s | About 0.1 s |

The first time you open the keyboard with Parakeet, iOS spends about 10 seconds getting it ready. Apple's model is used until then, and also if Parakeet can't run. Your dictionary, styles, and spacing work the same with both models and on a node.

### Languages

List the languages you speak under Settings → Languages You Speak. It starts with the ones your iPhone is set to. Kylian then prefers whatever knows all of them, and only removes English filler words such as "um" from English.

If you mix languages in a sentence, use Parakeet Ultra or a `standard` node. Apple's model listens for up to three of your languages, but writes the whole dictation in one.

### Teach it your words

When you correct a word that Kylian got wrong, such as a name, the keyboard asks **Learn "Kylian"?** Tap the check mark to add it to your dictionary. If you corrected several words, it asks about them one after another, and stops if you ignore it for 15 seconds. From then on Kylian writes it your way, and Parakeet Ultra also listens for it. Kylian only asks when the new word sounds like the old one and isn't in the iPhone's spelling dictionary, so rewording a sentence doesn't teach it anything. Everything it learns stays on the phone, and you can edit it in the dictionary.

### Use the iPhone keyboard

The keys follow the layout, sizes, and colors of Apple's keyboard, including accents on hold, the trackpad on the space bar, and auto-correction. Apple doesn't let other keyboards include its own, so there is no suggestion row and no swipe typing.

The row above the keys has, from left to right:

- **Menu**: opens Kylian's settings.
- **Profile**: shows the active profile and switches it. While you speak, it covers the row with an equalizer and a timer.
- **AI Compose** (sparkles): say what you want written, such as "tell Sam I'm running late".
- **Dictate** (microphone): types what you say.

The emoji key, or holding either round button, opens Apple's emoji keyboard with your own recents, and its ABC key brings you back. Emoji has to be one of the keyboards in Settings → General → Keyboard → Keyboards. Kylian shows its own emoji panel when it can't open Apple's: in landscape, in fields made for numbers, and on versions of iOS other than 27 unless Kylian and Emoji are your only keyboards. iOS doesn't share your recents with other keyboards, so that panel keeps its own.

Settings → Keyboard Buttons can change each one to undo, next profile, next keyboard, or nothing.

AI Compose uses the first entry in your list that can write. A computer needs [Ollama running and `[rewrite].enabled` on](#one-time-local-setup). The iPhone uses the model in Apple Intelligence, which needs iOS 26 and an iPhone 15 Pro or later with Apple Intelligence turned on, and also works when **This iPhone** is off. If nothing can write, Kylian types your words as you said them.

## Prerequisites

For the complete macOS workflow:

- macOS 14 or later.
- A Swift 6.2 toolchain and Xcode Command Line Tools, including `swift` and `codesign`.
- Rust stable with `cargo`.
- FFmpeg on `PATH`, or `LOCAL_DICTATION_FFMPEG_BINARY` pointing to it.
- `whisper-cli` and a compatible `ggml-*.bin` model, or `parakeet-cli` and a [Parakeet model](#parakeet).
- `git`, CMake, and `curl` for the included whisper.cpp bootstrap.
- Not required for Standard Dictation; required for AI Compose and AI Compose regeneration: Ollama running locally with the configured model.

For example, after installing Xcode Command Line Tools and Rust:

```bash
brew install cmake ffmpeg
```

Kylian can explicitly start an installed Ollama CLI with `ollama serve` from Local Engine settings or the menu bar. When Ollama is running, the same screen lists installed models and lets you choose the model Kylian sends for AI Compose and AI Compose regeneration. If the list is empty, pull a model yourself, for example `ollama pull llama3.2:3b`, then refresh. Kylian does not install Ollama, stop a server it did not launch, or configure the user's shared Ollama installation. The current client uses Ollama's loopback endpoint at `127.0.0.1:11434`.

## One-time local setup

From the repository root:

```bash
scripts/bootstrap-whisper-cpp.sh --model base.en --write-config
```

This clones whisper.cpp under `~/.local/share/local-dictation`, builds `whisper-cli`, downloads `ggml-base.en.bin`, and creates the local backend config. Choose another model, such as `small.en`, on the initial command if preferred.

The generated config disables local AI features so Standard Dictation works without Ollama. Enable `[rewrite].enabled` manually after starting Ollama and pulling the configured model before using AI Compose or AI Compose regeneration.

The bootstrap preserves an existing config and exits instead of overwriting it. `--force-config` is available only for an intentional replacement. Without `--write-config`, the script prints the environment variables needed to use the built binary and model.

The config path is:

```text
${XDG_CONFIG_HOME}/local-dictation/config.toml
```

when `XDG_CONFIG_HOME` is an absolute path, otherwise:

```text
~/.config/local-dictation/config.toml
```

## Primary development workflow

After the one-time setup, run this from the repository root:

```bash
scripts/dev.sh
```

The script:

1. validates the required macOS development commands;
2. starts the Rust backend through `scripts/run-local-backend.sh`;
3. waits for `/health` and explains degraded components;
4. builds the `Kylian` Swift package;
5. creates and ad-hoc signs a development-only app bundle;
6. launches the signed app through macOS LaunchServices and supervises the app and backend;
7. stops the backend when Kylian or the script exits.

The generated wrapper is:

```text
frontend/macos/.build/kylian-development/Kylian.app
```

It uses the stable development bundle ID `com.kylian.dictation.development`, supplies the microphone usage metadata that a bare Swift Package executable does not, and launches through LaunchServices so macOS attributes Microphone and Accessibility permissions to Kylian rather than the terminal. Do not run the executable inside the bundle directly when testing permissions. This wrapper is for local development only; it is not production packaging or backend bundling.

macOS may request Microphone and Accessibility permission on first use. Grant them to `Kylian (Development)` in System Settings if needed. `scripts/dev.sh` does not modify an existing config or manage Ollama.

Kylian Settings includes an Input Device picker. “System Default” follows the current macOS default whenever a recording begins; choosing a named microphone stores that device for later launches. If an explicitly selected microphone is disconnected, Kylian keeps the choice and asks you to reconnect it or select another device instead of silently recording from a different source.

The client defaults to `http://127.0.0.1:8787`. `scripts/dev.sh` automatically passes the backend's resolved loopback origin to the client. When launching the Swift executable independently against another port, set `KYLIAN_BACKEND_URL` to the same origin.

To run only the backend:

```bash
scripts/run-local-backend.sh
```

The wrapper respects a readable config and `LOCAL_DICTATION_*` overrides. Without a config, it uses the paths produced by the bootstrap and disables cleanup. Direct backend development also remains available:

```bash
cd backend
cargo run
```

## Docker backend-only workflow

Docker remains useful for reproducible backend-only testing. It does not build or run the native macOS client.

```bash
docker compose up --build
```

The image includes the Rust backend, FFmpeg, `whisper-cli`, and the selected whisper.cpp model. Defaults:

- model: `base.en`;
- Local AI features: disabled;
- API exposed on host loopback at `127.0.0.1:8787`;
- SQLite data stored in the `local-dictation-data` volume.

Use another model:

```bash
WHISPER_MODEL=small.en docker compose up --build
```

Test the backend:

```bash
curl http://127.0.0.1:8787/health
curl -F "audio=@sample.wav;type=audio/wav" -F rewrite=false http://127.0.0.1:8787/v1/dictate
```

Ollama is disabled in the Docker default because Kylian restricts LLM calls to loopback URLs. A host Ollama reached through `host.docker.internal` is not loopback inside the container. Use Docker for ASR-only testing, or run the backend directly on the host when testing Ollama.

## Configuration

See [config.example.toml](config.example.toml). Environment variables override file values where supported:

```bash
export LOCAL_DICTATION_CONFIG=/path/to/config.toml
export LOCAL_DICTATION_HOST=127.0.0.1
export LOCAL_DICTATION_PORT=8787
export LOCAL_DICTATION_FFMPEG_BINARY=ffmpeg
export LOCAL_DICTATION_TRANSCRIPTION_ENGINE=whisper_cpp
export LOCAL_DICTATION_WHISPER_BINARY=/path/to/whisper-cli
export LOCAL_DICTATION_WHISPER_MODEL=/path/to/ggml-base.en.bin
export LOCAL_DICTATION_MODEL_DIR=/path/to/parakeet-small
export LOCAL_DICTATION_THREADS=0
export LOCAL_DICTATION_OLLAMA_URL=http://127.0.0.1:11434
export LOCAL_DICTATION_OLLAMA_MODEL=llama3.1:8b
export LOCAL_DICTATION_REWRITE_ENABLED=true
export LOCAL_DICTATION_HISTORY_ENABLED=true
```

The service binds to `127.0.0.1:8787` by default. Non-loopback Ollama URLs are rejected. A non-loopback server bind requires explicit configuration and produces a warning.

### Parakeet

`engine = "parakeet"` has two forms. Set `model_dir` for the first, or `binary_path` and `model_path` for the second. If all are set, `model_dir` wins. If neither form is configured, the backend stops at startup and says so.

| | In process | `parakeet-cli` |
| --- | --- | --- |
| Settings | `model_dir`, optionally `num_threads` | `binary_path`, `model_path` |
| Model | From `scripts/download-speech-model.sh`, always loaded | A GGML file, loaded for each dictation |
| Transcribes while you speak | No | Yes |
| A request for a language it does not know | Returns wrong text | Fails with `invalid_language` |
| Made for | [Nodes](#run-a-transcription-node) | A backend on your own computer |

```toml
[transcription]
engine = "parakeet"
model_dir = "~/.local/share/local-dictation/models/parakeet-small"
```

#### parakeet-cli

This form uses NVIDIA's Parakeet TDT 0.6B v3 through `parakeet-cli`, which the bootstrap already builds next to `whisper-cli`. Whisper always processes a 30-second window, while Parakeet's work grows with the recording, so short dictations finish sooner on a CPU. On a 2013 laptop CPU a 4-second recording took 1.6 s instead of 2.9 s with `base.en`, but a 67-second one took 21 s instead of 14 s. It covers 25 European languages and detects which one is spoken; a request for any other language returns `invalid_language`.

```bash
cd ~/.local/share/local-dictation/whisper.cpp
curl -L -o models/ggml-parakeet-tdt-0.6b-v3-q4_k.bin \
  https://huggingface.co/ggml-org/parakeet-GGUF/resolve/main/ggml-parakeet-tdt-0.6b-v3-q4_k.bin
```

```toml
[transcription]
engine = "parakeet"
binary_path = "/path/to/whisper.cpp/build/bin/parakeet-cli"
model_path = "/path/to/whisper.cpp/models/ggml-parakeet-tdt-0.6b-v3-q4_k.bin"
```

With `parakeet-cli`, a 16 kHz mono 16-bit WAV upload is transcribed while it is still arriving, so a client that sends audio during the recording gets the text soon after the recording ends. On the same laptop, a sentence is typically ready after 0.3 s, and a minute of speech after 0.7 s. The request and response are the same as for a finished file. It uses no memory between dictations, but the longer the recording, the more it needs: one of 9 minutes and 20 seconds peaked at 4.2 GB. One dictation at a time gets this treatment, in addition to the `max_concurrent_jobs` that run on complete recordings. Others, other formats, and any failure use the complete recording.

Other Parakeet models that `parakeet-cli` can load work the same way. [Parakeet Ultra](https://huggingface.co/AshBuk/dabri-models), a third-party conversion of Moondream's fine-tune, is as fast and the same size, and copes much better with people talking in the background.

Startup also enforces resource-safety caps: `max_upload_bytes` may not exceed
100 MiB, `max_audio_duration_seconds` may not exceed 3600, and
`max_concurrent_jobs` may not exceed 32. The defaults remain 25 MiB, 600 seconds,
and one job.

Local AI features have one backend gate: `[rewrite].enabled` or
`LOCAL_DICTATION_REWRITE_ENABLED=true`. It controls AI Compose and AI Compose
regeneration; it does not affect Standard Dictation. Standard Dictation never
calls Ollama. Its selected profile is applied locally, with Very Casual
lowercasing the transcript and the other built-in profiles preserving it.

## Profiles and Raw mode

`GET /v1/profiles` is the source of truth for profile IDs, display names, descriptions, and rewrite behavior. The built-ins are returned in this order:

| ID | Name |
| --- | --- |
| `default` | Default |
| `casual` | Casual |
| `very_casual` | Very Casual |
| `formal` | Formal |
| `happy` | Happy |
| `summary_notes` | Summary/Notes |

Very Casual lowercases Standard Dictation locally. The other five built-in
profiles currently preserve the transcription locally. The shared prompt safety
rules remain backend-owned for AI features and are not invoked by Standard
Dictation.

Raw is a processing mode, not a profile. API callers can retain the selected
profile and send `rewrite=false` to bypass even local profile behavior. The
backend returns the transcription unchanged and records `cleanup_status:
"skipped"`. `profile=raw` is invalid.

## Supported audio uploads

Accepted declared content types:

- `audio/webm`
- `audio/mp4`
- `audio/x-m4a`
- `audio/wav`
- `audio/x-wav`
- `audio/vnd.wave`
- `audio/flac`
- `audio/x-flac`
- `audio/mpeg`
- `audio/mp3`

Uploads use a request-scoped temporary directory and are converted to mono 16 kHz signed 16-bit PCM WAV. Temporary files are removed after success, cancellation, timeout, or failure. Neither uploaded nor normalized audio is stored in SQLite.

## API

### `GET /health`

Returns HTTP 200 while the service is running. Missing dependencies produce `degraded` health rather than hiding component state:

```json
{
  "status": "degraded",
  "ready": true,
  "model": "ggml-base.en",
  "sample_rate": 16000,
  "device": "macos",
  "auth_required": false,
  "uptime_seconds": 42.5,
  "components": {
    "ffmpeg": "ready",
    "whisper": "ready",
    "model": "ready",
    "ollama": "unavailable",
    "history": "ready",
    "vocabulary": "ready",
    "vocabulary_hinting": "ready"
  }
}
```

`ready` says whether the backend can transcribe right now, whatever the optional parts report.

Component states are `ready`, `unavailable`, or `disabled`. An unavailable Ollama component does not prevent Standard Dictation; AI Compose reports a typed AI failure.

The `vocabulary` component checks storage. `vocabulary_hinting` checks whether the configured engine supports applying terms. Dictation works without either, so they do not change `status`. The `whisper` and `model` components report the binary and the model file for both `whisper-cli` and `parakeet-cli`. With Parakeet in process there is no binary, so `whisper` is `disabled` and `model` is `ready`.

### Personal vocabulary

The backend stores preferred spellings in the configured SQLite database, even when history is disabled. Deleting history leaves vocabulary intact. Changes apply to the next audio transcription, including raw Standard Dictation and AI Compose. Each request reads one ordered snapshot. `POST /v1/transcribe` and `GET /v1/stream` ignore the list, because their clients send their own dictionary. The list is never sent to Ollama, written to history, logged, or used for regeneration. As usual, a term that appears in the resulting transcript can reach history or AI Compose as part of that text.

- **Whisper** receives the preferred terms joined with `, ` as one `--prompt` argument. Use a `whisper-cli` build that advertises `--prompt` in `--help`, as the bootstrap build does. The hint is probabilistic and subject to the model's context limit. Local tools that can inspect process arguments may see the prompt while Whisper runs. An empty list, unreadable storage or unsupported flag leaves the prompt out.
- **Parakeet**, in either form, receives no prompt. The backend restores spelling after transcription by comparing consecutive words without case, accents or separators. Keys of at least five characters also allow English and Spanish sound-alikes. Keys of at least nine allow one sound-key edit at the same word count. Prefer distinctive terms. A common word that shares a spelling with a brand can also be capitalized.

Send JSON with `Content-Type: application/json` and a maximum body size of 64 KiB. A term is trimmed, keeps its spelling and internal spaces, and must contain 1–100 Unicode scalar values with no control characters or line breaks. NFC normalization and Unicode case folding detect duplicates. Accents remain significant. The dictionary holds at most 200 terms and 4,000 scalar values in total, excluding separators.

| Method and path | Request | HTTP 200 response |
| --- | --- | --- |
| `GET /v1/vocabulary` | — | `items` ordered by normalized key and `usage` |
| `POST /v1/vocabulary` | `{"term":"Kylian"}` | Created `item` and `usage` |
| `POST /v1/vocabulary/batch` | `{"terms":["pgvector","OpenAI API"]}` | Created `items` in input order and total `usage` |
| `GET /v1/vocabulary/:id` | — | `item` and `usage` |
| `PUT /v1/vocabulary/:id` | `{"term":"Kylian API"}` | Updated `item` with the same UUID and `usage` |
| `DELETE /v1/vocabulary/:id` | — | `usage` |
| `DELETE /v1/vocabulary` | — | Zeroed `usage` |

Example list response (timestamps are UTC RFC 3339 and may include fractional seconds)

```json
{
  "items": [{
    "id": "a4f70402-2730-4c38-b2ee-70368c8ddb9f",
    "term": "Kylian",
    "created_at": "2026-01-01T12:00:00Z",
    "updated_at": "2026-01-01T12:00:00Z"
  }],
  "usage": {"entries": 1, "entry_limit": 200, "characters": 6, "character_limit": 4000}
}
```

Batches are atomic. Send one string per line, including blanks to retain the original line numbers. Blank strings are skipped, commas stay inside terms, and an empty or all-blank batch fails. Per-term errors identify the one-based array position without echoing the term.

```json
{"error":{"code":"vocabulary_duplicate","message":"Line 2: This term already exists"}}
```

| HTTP status | Error codes |
| --- | --- |
| 400 | `vocabulary_term_empty`, `vocabulary_term_too_long`, `vocabulary_term_invalid`, `invalid_id`, `invalid_request` |
| 404 | `vocabulary_not_found` |
| 409 | `vocabulary_duplicate`, `vocabulary_entry_limit`, `vocabulary_character_limit` |
| 413 | `invalid_request` (body too large) |
| 503 | `vocabulary_unavailable` |

### `GET /v1/profiles`

Returns `default_profile` and the ordered built-in profiles. Each profile contains `id`, `name`, `description`, and `rewrites`.

### `POST /v1/dictate`

Multipart fields:

- `audio`: required file; exactly one.
- `mode`: optional `standard` (the default) or `ai_compose`.
- `profile`: optional; defaults to `default` and accepts one of the six IDs above.
- `language`: optional; `auto` or a lowercase 2–3 letter code.
- `rewrite`: optional literal `true` or `false`; for Standard Dictation, omitted or `true` applies local profile behavior and `false` requests raw output.
- `model`: optional installed Ollama model reference for AI Compose; when omitted, the backend uses its configured model.
- `client_metadata`: optional JSON with `name` and/or `platform`.

`profile` and `rewrite` are Standard Dictation fields. AI Compose rejects both, requires enabled local AI, and sends the complete raw transcript to the backend-owned composition prompt. The macOS client does not send selected text, clipboard contents, document contents, or active-application metadata.

Example:

```bash
curl \
  -F "audio=@sample.wav;type=audio/wav" \
  -F profile=default \
  -F language=en \
  -F rewrite=true \
  -F 'client_metadata={"name":"kylian","platform":"macos"}' \
  http://127.0.0.1:8787/v1/dictate
```

Full success response:

```json
{
  "id": "7f7b675b-79a6-47a8-a5ce-3c6a4a8a9ed3",
  "mode": "standard",
  "raw_text": "this is the original transcription",
  "final_text": "this is the original transcription",
  "profile": "default",
  "language": "en",
  "cleanup_status": "skipped",
  "rewrite_error_code": null,
  "compose_status": null,
  "compose_error_code": null,
  "delivery_status": "pending",
  "timings": {
    "transcription_ms": 1234,
    "rewrite_ms": 0,
    "total_ms": 1690
  }
}
```

Cleanup outcomes:

- `applied`: a local Standard Dictation profile transform changed the text. Very Casual uses this for lowercasing.
- `skipped`: no local transform was needed or requested. For Standard Dictation, `final_text` equals `raw_text`; AI Compose also reports cleanup as skipped and uses its separate Compose status.
- `failed`: retained for older history records from the previous optional-cleanup behavior; new Standard Dictation requests do not call Ollama and cannot fail AI cleanup.

For AI Compose, a successful response has `mode: "ai_compose"`, `cleanup_status: "skipped"`, `compose_status: "applied"`, and the generated result in `final_text`. If composition fails after transcription, the response still returns HTTP 200 with an empty `final_text`, `compose_status: "failed"`, a safe `compose_error_code`, and the saved job `id`; clients must not insert the raw request.

`pending` may appear in history while processing is in progress. If the client disconnects during composition, the job becomes `failed` and keeps its transcript, so it can be regenerated. Cancelling or closing `GET /v1/dictate/stream` removes it instead. `unknown` is reserved for ambiguous records migrated from the pre-Milestone-1 schema.

### `GET /v1/dictate/stream`

The two streaming endpoints take the same audio but serve different clients:

| | `GET /v1/dictate/stream` | `GET /v1/stream` |
| --- | --- | --- |
| For | Clients whose history the backend keeps, such as Linux | Clients that keep their own history, such as iOS |
| Stores the result | In history, if enabled | Never |
| Previews while speaking | Yes, with `parakeet-cli` | No |
| Text handling | Profiles, AI Compose, and the backend's vocabulary | Styles, spacing, and a dictionary sent by the client |

[`GET /v1/stream`](#post-v1transcribe-and-get-v1stream) is described below.

WebSocket endpoint for streaming 16 kHz mono signed 16-bit little-endian PCM audio while recording and receiving live partial transcripts before finalization:

1. Client sends a JSON `start` message (`{"type":"start","profile":"default","client_metadata":{"name":"Kylian Linux","platform":"linux"},"sample_rate":16000,"channels":1}` — accepting the same optional fields and validation rules as `POST /v1/dictate`).
2. Server responds with `{"type":"ready","live_preview":true}` (or `false` when running an engine without live transcription) or `{"type":"error","error":{"code":"...","message":"..."}}`.
3. Client streams binary PCM frames while speaking. When live transcription is active (`parakeet-cli`), server sends `{"type":"partial","text":"..."}` whenever a pass updates the transcript.
4. Client sends `{"type":"stop"}` to finalize, after which audio is ignored (or `{"type":"cancel"}` / closes the socket to cancel without creating history).
5. Server responds with `{"type":"final","dictation":{...}}` containing the same payload as `POST /v1/dictate`, or `{"type":"error",...}`.

Cross-origin browser WebSocket upgrades are rejected with HTTP 403.

### `GET /v1/history`

Accepts `limit` (default 50, maximum 100) and `offset` (default 0). Results are newest-first summaries without full transcript bodies.

Each summary includes `mode`, `profile` only for Standard Dictation, `language`, `text_preview`, cleanup/Compose outcomes, `delivery_status`, timings, timestamp, optional client metadata, and `revision_group_id`, `version`, and `version_count`. Only the latest version in each revision group is listed.

### `GET /v1/history/:id`

Returns the same structured processing and delivery outcome plus `raw_text`, `final_text`, explicit parent/revision linkage, and the summaries of every version in the revision group.

### `POST /v1/history/:id/regenerate`

Regenerates a saved Standard Dictation or AI Compose history item without audio and creates a new linked version. The original is never edited. Standard Dictation regeneration applies the selected profile locally; AI Compose regeneration uses Ollama. Send an optional edited raw transcript/request and, for Standard Dictation only, an optional built-in profile:

```bash
curl \
  -X POST \
  -H "Content-Type: application/json" \
  -d '{"edited_text":"Turn this into three bullets: ship the beta, update support, and verify health.","profile":"summary_notes"}' \
  http://127.0.0.1:8787/v1/history/7f7b675b-79a6-47a8-a5ce-3c6a4a8a9ed3/regenerate
```

`edited_text` must be non-empty and within the normal text-field limit. AI Compose regeneration never accepts `profile`. A failed regeneration remains as a linked version with its raw text and typed failure outcome, so it can be retried later.

### `POST /v1/transcribe` and `GET /v1/stream`

For clients that keep their own history. Neither stores anything. See [the comparison](#get-v1dictatestream) with the other streaming endpoint.

`POST /v1/transcribe` takes a multipart `file` (16 kHz mono 16-bit WAV) with optional `mode` (`formal`, `casual`, `very_casual`, `raw`), `context`, `smart_spacing`, and a JSON `dictionary`.

`GET /v1/stream` is a WebSocket. Send `{"type":"start"}` with the same options, then binary 16 kHz 16-bit PCM while recording, then `{"type":"stop"}`. The reply is a `final` event with `text`, `raw_text`, `duration_seconds`, `inference_ms`, `total_ms`, `model`, and `mode`, or an `error` event with a stable `code`. Silence gives empty `text`.

### `POST /v1/compose`

Writes what a request asks for, for clients that keep their own history. It stores nothing. AI Compose must be enabled in the configuration.

```bash
curl -H "Content-Type: application/json" \
  -d '{"text":"tell Sam I am running late"}' \
  http://127.0.0.1:8787/v1/compose
```

The reply has `text`, `model`, and `total_ms`. Requests hold up to 20,000 characters. Errors use the usual envelope, with `ai_engine_disabled` when local AI is off.

### `PUT /v1/history/:id/delivery`

The originating client reports its final delivery outcome after insertion is attempted:

```bash
curl \
  -X PUT \
  -H "Content-Type: application/json" \
  -d '{"status":"inserted"}' \
  http://127.0.0.1:8787/v1/history/7f7b675b-79a6-47a8-a5ce-3c6a4a8a9ed3/delivery
```

Only `inserted` and `copied_to_clipboard` are accepted:

```json
{
  "id": "7f7b675b-79a6-47a8-a5ce-3c6a4a8a9ed3",
  "delivery_status": "inserted"
}
```

The operation is idempotent. Clients cannot report `pending`. Invalid state values return the structured `invalid_request` error.

### `DELETE /v1/history/:id`

Deletes a stored job and returns HTTP 204.

When history is disabled, dictation still succeeds without persistence. History reads, deletion, and delivery reporting return `history_disabled`; delivery reporting failure must not invalidate text already inserted or copied by the client.

## Fatal error contract

Fatal request, audio, transcription, and history failures use:

```json
{
  "error": {
    "code": "transcription_failed",
    "message": "Human-readable message"
  }
}
```

Stable fatal codes include `missing_audio`, `unsupported_audio_format`, `invalid_audio`, `upload_too_large`, `audio_processing_failed`, `audio_processing_timeout`, `audio_too_long`, `ffmpeg_binary_missing`, `transcription_binary_missing`, `model_file_missing`, `no_speech_detected`, `transcription_failed`, `transcription_timeout`, `invalid_profile`, `invalid_language`, `invalid_request`, `invalid_id`, `history_disabled`, `history_not_found`, `history_failed`, and `internal_error`.

Cleanup failure codes are response/history metadata after a successful transcription, not fatal `POST /v1/dictate` errors. Error bodies and diagnostics do not expose subprocess stderr, SQL details, local paths, audio, prompts, or transcript contents.

## Validation

Backend:

```bash
cd backend
cargo fmt --check
cargo clippy --all-targets --all-features -- -D warnings
cargo test
```

macOS:

```bash
swift build --package-path frontend/macos
swift test --package-path frontend/macos
```

iOS (needs XcodeGen and an iPhone simulator; use any installed model):

```bash
cd frontend/ios
xcodegen generate
xcodebuild test -project Kylian.xcodeproj -scheme Kylian \
  -destination 'platform=iOS Simulator,name=iPhone 17'
```

Android:

```bash
cd frontend/android
./gradlew :app:testDebugUnitTest :app:lintDebug
```

If `xcode-select` points at a Command Line Tools SDK without the Swift Testing runtime, select full Xcode or prefix the test command with `DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer`.

Shell:

```bash
bash -n scripts/bootstrap-whisper-cpp.sh
bash -n scripts/run-local-backend.sh
bash -n scripts/dev.sh
```

Run `shellcheck` on the scripts when it is installed. Automated tests use fakes and do not type into the active application or require a live whisper model, FFmpeg process, or Ollama service.

## Troubleshooting

- `ffmpeg: unavailable`: install FFmpeg or set `LOCAL_DICTATION_FFMPEG_BINARY`.
- `whisper: unavailable`: run the bootstrap or set `LOCAL_DICTATION_WHISPER_BINARY`.
- `model: unavailable`: run the bootstrap or set `LOCAL_DICTATION_WHISPER_MODEL`.
- `ollama: unavailable`: choose Start Ollama in Kylian's Local Engine settings or menu bar, then pull and select an installed model. You can also run `ollama serve` and `ollama pull <model>` manually. Standard Dictation remains available; AI Compose reports a typed AI failure.
- `The AI model is missing`: open Settings > Local Engine, refresh Ollama models, and choose one that is installed. If none are listed, run `ollama pull <model>` first. This is only required for AI features.
- `history: unavailable`: check the configured SQLite path and directory permissions.
- Microphone or Accessibility denied: enable `Kylian (Development)` under Privacy & Security, then relaunch `scripts/dev.sh`.
- `No speech was detected`: choose a working Input Device in Kylian Settings. If a Bluetooth microphone is switching routes, reconnect it or select the built-in or USB microphone and retry.
- Port 8787 already in use:

  ```bash
  lsof -nP -iTCP:8787 -sTCP:LISTEN
  LOCAL_DICTATION_PORT=8788 scripts/dev.sh
  ```
