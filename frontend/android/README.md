# Kylian for Android

A voice keyboard for Android 14 and later, built for Android 17. Tap the keyboard switch button, speak, tap the check mark, and the text appears in whatever app you are using. Your normal keyboard comes back by itself.

By default, speech recognition runs **on the phone** using NVIDIA Parakeet (quantized Q4_K via `whisper.cpp`'s GGML runtime). After a one-time model download (~416 MB), dictation works completely offline — speech never leaves the phone. With [AI Compose](#ai-compose-optional) you say what you want written, and a second model on the phone writes it. You can also switch to a Kylian backend on your computer for everything, for shared history/dictionary or lower-memory phones.

## Why a keyboard

Dictation apps on Android usually draw a bubble over other apps and type through an accessibility service. That takes three sensitive permissions, and Android 17's Advanced Protection turns off accessibility access for apps that are not accessibility tools.

An input method can type into any app by design, so the microphone is the only permission Kylian always needs:

| Permission | When |
| --- | --- |
| Microphone | Always. Kylian records only while its panel is on screen. |
| Internet | Only to download the models once, or when using a Kylian backend on your computer. |
| Local network | Only if you use a computer backend on a home or office network, such as `192.168.x.x`. Tailscale addresses do not need it. |

## Set up

### On this phone (default)

1. Install the app and open it.
2. Next to **Speech model**, tap **Download** to get Parakeet Ultra (416 MB, SHA-256 verified, 25 European languages with automatic detection). Once it is there, the **Model** row lets you download the official `ggml-org` Parakeet v3 model, switch between them, or delete them.
3. Allow the **Microphone** and turn on **Kylian voice** in Android's keyboard settings.
4. Tap any text field, then tap the keyboard switch button in the bottom right corner. Long-press it to choose from a list if you have more than two keyboards.

The AOSP keyboard, which GrapheneOS ships, opens Kylian from its own microphone key. Gboard's microphone key always uses Google's voice typing.

### Clean dictation and tone

On this phone, Kylian cleans up what you dictate before it types it:

| You say | Kylian types |
| --- | --- |
| Um, so I think we should, we should wait. | So I think we should wait. |
| Let's meet at 2, no, 3. | Let's meet at 3. |
| I live on Maple Street. Sorry, Maple Avenue. | I live on Maple Avenue. |

Fillers, repeats and clear corrections like these need nothing extra. The model that [AI Compose](#ai-compose-optional) downloads also handles corrections that are said in other ways, and improves punctuation and misheard words. Turn all of it off with **Clean up dictation**.

**Tone** sets how it is written down. It never changes your words:

| Tone | Example |
| --- | --- |
| Formal | Hey, are you free tonight? I was thinking we could get dinner, but only if you're not too tired. |
| Casual | Hey are you free tonight? I was thinking we could get dinner but only if you're not too tired |
| Very casual | hey are you free tonight? i was thinking we could get dinner but only if you're not too tired |

**Auto-capitalization** is a switch of its own for the two casual tones, like on a normal keyboard. Casual starts with it on and very casual with it off. Without it, only the names in your dictionary and spellings such as "iPhone" and "NASA" keep their capitals.

Kylian starts with a capital only where a normal keyboard would: in an empty field, on a new line, and after a period, question mark or exclamation mark. In the middle of a sentence it goes on in lowercase, in every tone. "I", days and months keep their capital there, and so do names in your dictionary. In fields that ask keyboards for no capitals, such as many search boxes, the casual tones start in lowercase too.

### AI Compose (optional)

AI Compose writes what you ask for, such as "tell Sam I'm running late". Tap **AI Compose** in the keyboard before or while you talk. The button is there once something can write:

**On this phone** (needs 8 GB of memory). Tap **Download** next to **AI Compose** to get Google's Gemma 4 E2B: a 2.5 GB download that takes up 3.3 GB once it is in use. Everything stays on the phone and works offline. On a Pixel 6 Pro, the text starts to appear within about a second of your last word. English works best. In other languages it now and then types your request as you said it.

**On your computer**, for phones with less memory. The phone still does the listening, and sends the text of the request:

1. On the computer, run a Kylian backend that has `POST /v1/compose`, [start Ollama and set `[rewrite].enabled`](../../README.md#one-time-local-setup), and publish the backend as in step 1 [below](#your-computer-optional). Use a model such as `llama3.2:3b` or larger: the 1B models we tried ignored the request.
2. In Kylian on the phone, tap **Connect** next to **AI Compose on your computer** and enter the address. You stay in the **On this phone** mode.

With the model on the phone, Kylian always uses that one.

### Your computer (optional)

Switch the mode selector at the top of Kylian to **Your computer** to dictate through a remote Kylian backend (for shared history/dictionary):

1. Keep the backend on `127.0.0.1` and publish it to your own [Tailscale](https://tailscale.com) tailnet over HTTPS:

   ```bash
   tailscale serve --bg --set-path /kylian http://127.0.0.1:8787
   ```

   The backend has no login, so anyone who can open that address can dictate and read the history. Do not publish it to the internet, for example with `tailscale funnel`.

2. Tap **Your computer** in Kylian and enter the address. A link such as `kylian://connect?server=https://my-computer.tailnet.ts.net/kylian` fills it in (handy as a QR code); Kylian always asks before switching.

## How it behaves

- **Live streaming transcription.** Audio is captured in 40 ms slices and transcribed while you speak. On-device Parakeet loads as the voice panel opens, on four cores and in about 0.3 seconds, and transcribes about once a second, so the panel shows your words phrase by phrase and little is left to do when you tap the check mark. No pass covers more than about 25 seconds, however long you talk. The last words on the panel can still change; nothing is typed into the app before you tap the check mark. In computer mode, audio streams over chunked HTTP.
- **Ready when you switch.** Android usually keeps Kylian in memory, and then the microphone is on about a quarter of a second after you switch. After an update, Kylian loads by itself. When Android has to start it from nothing, about half of the time until the microphone is on goes to creating the process. Both models load while you talk.
- **The first words show up right away.** Until there is enough speech for a real pass, Parakeet takes quick looks at the first words. They are only for the panel, and never end up in your text.
- **Cleanup never makes things up.** The model only proposes changes. Each one is used only if there is a visible reason for it, such as a filler, a repeat, a spoken correction or a word that sounds the same. Otherwise your own words stay, so a question you dictate is typed and not answered. History keeps both versions.
- **Cleanup runs while you talk**, sentence by sentence, so a dictation of five minutes is ready about as fast as a short one. When you tap the check mark, Kylian types what is certain right away. For the rest, it only waits for the model if your last words sound like a correction that its rules can't settle. That never takes more than four seconds: whatever is not finished by then is typed the way the rules left it.
- **Plain dictation never waits for the model to load.** That takes three to four seconds, and is only needed when Android has ended it in the meantime. If you are done sooner, only the rules are used. The same goes for a model that crashed.
- **Cleanup takes power.** With the model, a dictation takes about a third more, measured with the power meters of a Pixel 6 Pro and a 7 Pro. After the first minute, Kylian only uses the model where something sounds like it needs a change, because a warm phone transcribes more slowly. In Battery Saver it does that from the start, and leaves your last sentence until you are done.
- **Downloads.** A model download continues when you leave the app, and picks up where it stopped if it is interrupted.
- **Memory hygiene.** The loaded on-device model uses ~466 MB of native RAM during live dictation and is unloaded automatically after 5 minutes of inactivity or when Android requests a memory trim.
- **Nothing gets lost.** Recordings stay in memory only and are never written to storage. If a remote connection drops, Kylian resends automatically or keeps the recording until you retry or cancel.
- **Text goes where you finished dictating.** If you have moved to another field by the time the text is ready, it goes to the clipboard instead.
- **Closing the panel stops the microphone.** Less than a second of audio is dropped. Anything longer is transcribed and copied to the clipboard if the field is gone.
- **Password fields** never record. For fields that ask keyboards not to learn, such as private browser tabs, Kylian keeps no history: in on-device mode nothing is stored in the first place, and in computer mode the entry is removed from the backend after delivery.
- **Dictionary.** Names and words you want spelled your way. Stored locally in SQLite in on-device mode (applied as phonetic/spelling post-correction to Parakeet output) or on the backend in computer mode. Paste a list to add one per line, or select a word in any app and choose “Add to Kylian dictionary”.
- **History.** Tap an entry to copy or delete it, or delete everything at once with “Delete all”. In computer mode that also deletes what your other devices dictated through that computer.
- **The writing model** loads when you start to dictate with cleanup on, or pick AI Compose, and uses about 320 MB of its own. The rest is a file that Android can drop at any time. It runs in a process of its own. Android pauses that a few seconds after you dictate, and ends it when other apps need the memory. While Kylian’s own screen is open, it is unloaded after 15 minutes without a request. If it fails, the keyboard still has your words. History keeps both what you said and what was written.
- **AI Compose starts early.** The model on the phone starts writing when you pause, and starts over if you go on, so a short text is often done when you tap the check mark. That takes some extra battery, so Kylian waits for the check mark in Battery Saver. A computer never gets a request before you tap it.
- **AI Compose types while it writes.** The cancel button takes everything back. If you leave the field before the text is finished, the part that was typed stays there and the whole text goes to the clipboard.
- **AI Compose on your computer** sends the text of the request, never the audio, and the backend stores neither the request nor the answer. The keyboard contacts the computer only after you pick AI Compose, so plain dictation stays offline and just as fast. In computer mode, AI Compose appears when the backend reports that Ollama is ready.
- **If nothing can write**, Kylian types your words as you said them and tells you why. If no text appears for 4 seconds, the check mark lets you use your own words instead of waiting. After a minute Kylian does that by itself.

## Develop

You need JDK 21, the Android SDK with platform 37, NDK `28.0.13004108`, and CMake `3.31.6`. Set `ANDROID_HOME`, then:

```bash
cd frontend/android
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

CMake automatically fetches a pinned `whisper.cpp` source archive (SHA-256 verified) to build `libkylian_parakeet.so` with 16 KB ELF page alignment. To build offline against an existing local `whisper.cpp` checkout, set `KYLIAN_WHISPER_CPP_DIR=/path/to/whisper.cpp` (or pass `-PkylianWhisperCppDir=...`). Gradle downloads the C library of [LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM) once (136 MB for all platforms, SHA-256 verified) for `libkylian_writer.so`. To build a single ABI (for example `arm64-v8a` only), pass `-PkylianAbis=arm64-v8a`.

There is no release signing key yet, so release builds are signed with your local debug key.

To use a backend on the development machine over USB:

```bash
adb reverse tcp:8787 tcp:8787
adb shell am start -d "'kylian://connect?server=http://127.0.0.1:8787'"
```

| Package | Contents |
| --- | --- |
| `cpp` | CMake build and the JNI bridges to `whisper.cpp`'s Parakeet engine (`libkylian_parakeet.so`) and to LiteRT-LM (`libkylian_writer.so`) |
| `local` | On-device Parakeet engine, live transcriber, SHA-256 model downloader, local SQLite dictionary & history, and phonetic vocabulary corrector |
| `api` | Optional remote backend client, store interfaces, models, and safe-address rules |
| `audio` | Microphone capture and the in-memory PCM buffer |
| `session` | The dictation state machine, independent of Android |
| `cleanup` | Clean dictation: fillers, the check on every change the model proposes, and the tones |
| `writer` | The language model on the phone, for AI Compose and cleanup: its own process, its instructions, and the keyboard's connection to it |
| `ime` | The voice keyboard: panel, text insertion, switching back |
| `ui` | Setup, model management, preferences, dictionary, and history |
