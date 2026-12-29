# AGENTS.md

## Project

Build Kylian, a fast, private, local-first dictation product.

Kylian currently consists of:

- A platform-neutral Rust backend in `backend/`.
- A native macOS client in `frontend/macos/`.
- An iOS app and keyboard in `frontend/ios/`, forked from LocalWhisper.
- A Linux client for Wayland desktops in `frontend/linux/`.
- A native Android client in `frontend/android/`. It is an input method; read [`frontend/android/README.md`](frontend/android/README.md) before changing it.

The backend accepts audio, transcribes it locally, optionally cleans or transforms the transcript with a local LLM, stores local history, and returns structured results. The macOS client owns recording, global shortcuts, native overlays, text insertion, permissions, and other platform-specific behavior.

Future clients may target Windows and browser extensions. Preserve clean backend boundaries so no client depends on another platform's concepts.

## Current milestone

The active product milestone is:

- [`docs/milestones/01-standard-dictation.md`](docs/milestones/01-standard-dictation.md)

When assigned that milestone, read the entire file before making changes and implement only its stated scope. Its explicit non-goals are binding.

Do not begin a later milestone unless the user explicitly asks for it.

## Current repository state

The backend MVP already exists. It includes:

- Axum and Tokio HTTP service.
- `GET /health`.
- `POST /v1/dictate`.
- FFmpeg audio normalization.
- whisper.cpp CLI transcription.
- Parakeet transcription, in process through sherpa-onnx when `model_dir` is set and through `parakeet-cli` otherwise. Only `parakeet-cli` transcribes while the user is still speaking.
- `GET /v1/dictate/stream`, the streaming form of `POST /v1/dictate`, with previews and history.
- `POST /v1/transcribe`, `GET /v1/stream`, and `POST /v1/compose` for clients that own their history. These store nothing.
- A personal vocabulary, with endpoints to manage it.
- A Linux container for running a node (`Dockerfile.node`).
- Optional Ollama rewriting.
- Built-in profiles.
- SQLite history and history endpoints.
- TOML configuration with environment overrides.
- Structured JSON errors.
- Dependency-injected traits for external components.
- Backend integration tests.

The macOS client already includes:

- SwiftUI application structure.
- Microphone recording support.
- Backend API models and client.
- Health, profiles, and history integration.
- An initial control-center interface.

Inspect the implementation before assuming something is missing. Extend existing modules instead of creating parallel replacements.

The working tree may contain user-owned changes, including the rename to Kylian. Preserve unrelated staged, unstaged, and untracked work. Never reset or revert it as part of a milestone.

## Product principles

Prioritize:

- Privacy.
- Low perceived latency.
- Reliable recovery when optional processing fails.
- Local operation.
- Native platform behavior.
- Clear API and module boundaries.
- Future client portability.
- Simple development and eventual installation.

The core product must not depend on a cloud service.

Default local components are:

- whisper.cpp for speech recognition, or Apple's built-in model on the iPhone.
- Ollama for optional AI cleanup and transformation.
- SQLite for local history.

Ollama is optional. A successful transcript must not be lost because optional rewriting is disabled or unavailable.

## Architectural boundaries

### Rust backend owns

- HTTP and streaming APIs.
- Request validation and response serialization.
- Audio upload validation and normalization.
- Transcription engine integration.
- Rewrite engine integration and shared prompt rules.
- Profile definitions and persistence.
- Vocabulary persistence.
- Dictation processing history.
- Configuration and capability reporting.
- Typed domain and API errors.

The backend must remain platform-neutral. Do not add macOS shortcut, Accessibility, clipboard, active-application, overlay, or permission concepts to Rust processing layers.

### Platform clients own

- Microphone capture.
- Global shortcut registration.
- Recording interaction.
- Native overlays and notifications.
- Active application and selection handling.
- Text insertion and clipboard fallback.
- Platform permissions.
- Client preferences.
- Launching or monitoring the backend when a future milestone requires it.

### Nodes and clients

- A node is any computer running the backend. It must work on Linux, macOS, and Windows, so nothing it needs may be Apple-only.
- The iOS app chooses between nodes, and owns its dictation history and personal dictionary, so nodes stay interchangeable. The macOS, Linux, and Android clients each use one backend, which keeps their history and vocabulary.
- When the Android app transcribes on the phone, its audio, history, and dictionary stay there. AI Compose uses the writing model on the phone if it is downloaded. Otherwise the text of the request goes to `POST /v1/compose` on the user's computer, and the keyboard contacts that computer only after the user picks AI Compose. If neither can write, it types the spoken words.
- Android's writing model runs in its own process (`WriterService`), so it can't take the keyboard down. Its rules follow `Composer.swift`; test changes to `WriterPrompt.kt` against the real model. It may start on a request while the user is still talking, because nothing leaves the phone; a computer gets the request only after the user is done.
- The same model cleans up plain dictation on Android. It only proposes a text: `Edits.kt` decides about every change, so that nothing is answered, translated, added or lost. Keep that check when you change `CleanupPrompt.kt`, and dictation must never wait for a model that is still loading.
- The order of the node list is its priority. On iOS, an entry that knows more of the user's languages comes first, because a model writes nonsense for a language it doesn't know. The iOS app keeps all of a dictation's audio in memory until it has a transcript, so any node can take over.
- "This iPhone" in that list is not a node. It is an iOS feature that uses Apple's speech model or Parakeet Ultra, so it may be Apple-only. It must give the same text as a node: `backend/src/cleanup.rs` and `TranscriptCleanup.swift` share the fixture `backend/tests/fixtures/cleanup.json`.
- Parakeet on the iPhone runs inside the keyboard, where iOS stops anything that uses too much memory. `Packages/Parakeet` wraps the library, and `PhoneParakeet.swift` guards every load. The limit isn't enforced in the simulator, so test changes to either on a real iPhone, in the keyboard.
- The iOS keyboard learns only words the user approved, only from corrections of misheard words, and only into the dictionary on the phone.
- Reach nodes through Tailscale Serve, with the backend still bound to loopback. There are no accounts.
- AI Compose on iOS uses the first entry in the list that can write. "This iPhone" writes with Apple's model and its own prompt, in `Composer.swift`; test changes to that prompt against the real model.
- Apple's keyboard can't be embedded, so `KylianKeyboard/Keys` copies its layout from measurements. Compare changes with screenshots of the real one.
- `AppleEmojiKeyboard.swift` opens Apple's emoji keyboard through the globe key's menu, using positions measured on one version of iOS. For a new major version, measure `GlobeMenu` again before raising `GlobeMenu.measuredOn`; a wrong position opens another keyboard.
- iOS records inside the keyboard with a hidden web view. Never replace that with a switch to the app, except as a fallback.

### Shared contract

- Keep public endpoints versioned under `/v1`.
- Prefer additive API evolution.
- Use typed request and response models.
- Use explicit status enums rather than loosely related Boolean flags.
- Keep backend and client models synchronized.
- Add forward database migrations for persisted schema changes.
- Do not silently rewrite old migrations in a way that only works for new databases.

## Local-first and privacy requirements

- Bind the backend to `127.0.0.1` by default.
- Do not expose it externally unless explicitly configured.
- Do not require external network services at runtime.
- Localhost services such as Ollama are permitted.
- Do not add telemetry.
- Do not store audio.
- Use request-scoped temporary files and remove them after success, cancellation, timeout, or failure.
- Do not log transcript or selected-text contents under normal logging.
- Treat uploaded audio, multipart fields, profile prompts, configuration, and client metadata as untrusted input.
- Limit upload size and audio duration.
- Validate declared file types and decoded audio.
- Use fixed subprocess arguments; never construct a shell command from user input.
- Keep secrets and sensitive content out of errors and diagnostics.

## Backend structure

Keep the existing modular layout:

```text
backend/
  src/
    api/
    audio/
    config/
    errors/
    history/
    profiles/
    rewrite/
    transcription/
    vocabulary/
    cleanup.rs
    lib.rs
    main.rs
```

Prefer small, focused modules and clear data flow:

`request -> validation -> audio preparation -> transcription -> optional rewrite -> history -> response`

Use traits at external boundaries so tests can replace:

- Audio processing.
- Transcription engines.
- Rewrite engines.
- History repositories.

Keep subprocess invocation simple and safe. Do not introduce native whisper bindings or a general job system unless the active milestone requires them.

## macOS structure

Keep SwiftUI views focused on presentation.

Place operating-system behavior behind focused services or protocols, including:

- Shortcuts.
- Audio capture.
- Dictation coordination.
- Floating overlay presentation.
- Active target capture.
- Accessibility insertion.
- Pasteboard management.
- Preferences.
- Backend API access.

Do not turn `ContentView` or a single application view model into the entire product architecture. State transitions and fallback decisions must be testable without interacting with the developer's active desktop.

Production builds must not expose developer-only recording or diagnostic controls unless an active milestone explicitly requires them.

## Errors and recovery

Fatal API errors use the structured envelope:

```json
{
  "error": {
    "code": "transcription_failed",
    "message": "Human-readable message"
  }
}
```

Use stable, machine-readable codes and calm, actionable user messages.

Distinguish:

- Fatal failures that produce no usable transcript.
- Optional rewrite failures where raw text remains usable.
- Delivery fallbacks where text is placed on the clipboard.

Do not present a recoverable fallback as a catastrophic error.

## Configuration

The default backend configuration path is:

```text
~/.config/local-dictation/config.toml
```

Configuration files provide defaults. Environment variables override them where supported.

Preserve support for the existing `LOCAL_DICTATION_*` variables unless an active milestone explicitly migrates them.

Validate configuration at startup. Loopback-only defaults and local-service restrictions must remain secure.

## Database

Use SQLite for local history.

Persist text and processing metadata required by the active milestone. Never store uploaded or normalized audio.

For schema changes:

- Add a new forward migration.
- Test a new empty database.
- Test upgrading the previous schema.
- Keep reads and writes typed.
- Preserve history-disabled operation.

## Coding standards

### General

- Prefer clear, boring implementations.
- Keep modules small and responsibilities explicit.
- Avoid global mutable state.
- Use dependency injection at meaningful boundaries.
- Avoid premature optimization.
- Preserve unrelated user changes.
- Do not add a dependency when the platform or existing stack already provides a clear solution.
- Update relevant documentation when a public command, API, configuration field, or user-visible behavior changes.

### Rust

- Use typed errors and domain values.
- Avoid panics in request and runtime paths.
- Do not hold blocking work on Tokio executor threads.
- Pass subprocess arguments directly to `Command`; never invoke a shell with user-controlled strings.
- Keep API handlers thin.

### Swift

- Keep operating-system APIs out of SwiftUI views.
- Use explicit state models for multi-stage workflows.
- Use protocols/fakes for shortcut, audio, Accessibility, pasteboard, and API tests.
- Keep UI updates on the main actor.
- Ensure background operations are cancellable where the milestone requires cancellation.

## Validation

Run checks relevant to every changed area.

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

If a Swift test target does not yet exist and the milestone changes macOS behavior, add one.

Shell scripts should be checked with `bash -n` and `shellcheck` when available.

Never claim completion based only on compilation. Run the active milestone's manual acceptance scenarios when they are possible in the current environment. Report any scenario that still requires user verification.

## Agent workflow

Before implementation:

1. Read this file completely.
2. Read the active milestone completely.
3. Inspect `git status` and preserve user changes.
4. Inspect the relevant implementation and tests.
5. Run the existing checks for the areas being changed.
6. Confirm the milestone's explicit non-goals.

During implementation:

1. Work in the milestone's documented order.
2. Keep changes scoped to the current checkpoint.
3. Add or update tests with behavior changes.
4. Keep the repository buildable.
5. Do not silently broaden the milestone.

Before handoff:

1. Run formatting, linting, tests, and builds.
2. Run or clearly report manual acceptance coverage.
3. Review the diff for unrelated changes.
4. Update affected documentation.
5. Summarize completed behavior, verification, and remaining user checks.

If a required choice would materially change product behavior beyond the active milestone, stop and ask the user rather than guessing.

## Deferred product areas

Unless the active milestone or user explicitly brings them into scope, do not implement:

- AI Compose.
- AI Edit Selection.
- Profile-specific shortcuts.
- Custom profiles.
- Vocabulary management screens in the macOS and Linux clients.
- History regeneration and version chains.
- Partial transcripts while speaking in clients other than Linux and Android.
- Native whisper bindings.
- Production backend bundling.
- Model download UI in clients other than iOS and Android.
- Full onboarding.
- Clients other than macOS, iOS, Linux, and Android.
- Cloud sync.
- User accounts.
- Billing.
- Telemetry.
- Diarization.
