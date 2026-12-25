# Kylian for Android

A voice keyboard for Android 14 and later, built for Android 17. Tap the keyboard switch button, speak, tap the check mark, and the text appears in whatever app you are using. Your normal keyboard comes back by itself.

By default, speech recognition runs **on the phone** using NVIDIA Parakeet (quantized Q4_K via `whisper.cpp`'s GGML runtime). After a one-time model download (~416 MB), dictation works completely offline — speech never leaves the phone. You can also switch to a Kylian backend on your computer for shared history/dictionary, AI Compose, or lower-memory phones.

## Why a keyboard

Dictation apps on Android usually draw a bubble over other apps and type through an accessibility service. That takes three sensitive permissions, and Android 17's Advanced Protection turns off accessibility access for apps that are not accessibility tools.

An input method can type into any app by design, so the microphone is the only permission Kylian always needs:

| Permission | When |
| --- | --- |
| Microphone | Always. Kylian records only while its panel is on screen. |
| Internet | Only for the one-time speech model download, or when using a Kylian backend on your computer. |
| Local network | Only if you use a computer backend on a home or office network, such as `192.168.x.x`. Tailscale addresses do not need it. |

## Set up

### On this phone (default)

1. Install the app and open it.
2. Next to **Speech model**, tap **Download** to get Parakeet Ultra (416 MB, SHA-256 verified, 25 European languages with automatic detection). Once it is there, the **Model** row lets you download the official `ggml-org` Parakeet v3 model, switch between them, or delete them.
3. Allow the **Microphone** and turn on **Kylian voice** in Android's keyboard settings.
4. Tap any text field, then tap the keyboard switch button in the bottom right corner. Long-press it to choose from a list if you have more than two keyboards.

The AOSP keyboard, which GrapheneOS ships, opens Kylian from its own microphone key. Gboard's microphone key always uses Google's voice typing.

### Your computer (optional)

Switch the mode selector at the top of Kylian to **Your computer** to dictate through a remote Kylian backend (for shared history/dictionary or AI Compose):

1. Keep the backend on `127.0.0.1` and publish it to your own [Tailscale](https://tailscale.com) tailnet over HTTPS:

   ```bash
   tailscale serve --bg --set-path /kylian http://127.0.0.1:8787
   ```

   The backend has no login, so anyone who can open that address can dictate and read the history. Do not publish it to the internet, for example with `tailscale funnel`.

2. Tap **Your computer** in Kylian and enter the address. A link such as `kylian://connect?server=https://my-computer.tailnet.ts.net/kylian` fills it in (handy as a QR code); Kylian always asks before switching.

## How it behaves

- **Live streaming transcription.** Audio is captured in 40 ms slices and transcribed while you speak. On-device Parakeet pre-warms as the voice panel opens and transcribes about once a second, so the panel shows your words phrase by phrase and little is left to do when you tap the check mark. The last words on the panel can still change; nothing is typed into the app before you tap it. In computer mode, audio streams over chunked HTTP.
- **Memory hygiene.** The loaded on-device model uses ~466 MB of native RAM during live dictation and is unloaded automatically after 5 minutes of inactivity or when Android requests a memory trim.
- **Nothing gets lost.** Recordings stay in memory only and are never written to storage. If a remote connection drops, Kylian resends automatically or keeps the recording until you retry or cancel.
- **Text goes where you finished dictating.** If you have moved to another field by the time the text is ready, it goes to the clipboard instead.
- **Closing the panel stops the microphone.** Less than a second of audio is dropped. Anything longer is transcribed and copied to the clipboard if the field is gone.
- **Password fields** never record. For fields that ask keyboards not to learn, such as private browser tabs, Kylian keeps no history: in on-device mode nothing is stored in the first place, and in computer mode the entry is removed from the backend after delivery.
- **Dictionary.** Names and words you want spelled your way. Stored locally in SQLite in on-device mode (applied as phonetic/spelling post-correction to Parakeet output) or on the backend in computer mode. Paste a list to add one per line, or select a word in any app and choose “Add to Kylian dictionary”.
- **AI Compose** appears in computer mode when the backend reports that Ollama is ready. You can switch to it while you are already talking.

## Develop

You need JDK 21, the Android SDK with platform 37, NDK `28.0.13004108`, and CMake `3.31.6`. Set `ANDROID_HOME`, then:

```bash
cd frontend/android
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

CMake automatically fetches a pinned `whisper.cpp` source archive (SHA-256 verified) to build `libkylian_parakeet.so` with 16 KB ELF page alignment. To build offline against an existing local `whisper.cpp` checkout, set `KYLIAN_WHISPER_CPP_DIR=/path/to/whisper.cpp` (or pass `-PkylianWhisperCppDir=...`). To build a single ABI (for example `arm64-v8a` only), pass `-PkylianAbis=arm64-v8a`.

There is no release signing key yet, so release builds are signed with your local debug key.

To use a backend on the development machine over USB:

```bash
adb reverse tcp:8787 tcp:8787
adb shell am start -d "'kylian://connect?server=http://127.0.0.1:8787'"
```

| Package | Contents |
| --- | --- |
| `cpp` | CMake build and JNI bridge (`libkylian_parakeet.so`) to `whisper.cpp`'s Parakeet engine |
| `local` | On-device Parakeet engine, live transcriber, SHA-256 model downloader, local SQLite dictionary & history, and phonetic vocabulary corrector |
| `api` | Optional remote backend client, store interfaces, models, and safe-address rules |
| `audio` | Microphone capture and the in-memory PCM buffer |
| `session` | The dictation state machine, independent of Android |
| `ime` | The voice keyboard: panel, text insertion, switching back |
| `ui` | Setup, model management, preferences, dictionary, and history |
