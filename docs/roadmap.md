# Roadmap

Draft, 2026-12-25. Kylian is an open-source alternative to Wispr Flow: dictation from your
phone's keyboard or your Mac, transcribed by computers you own.

Each stage should leave something worth using on its own. Sizes are relative: S, M, L.

## Done

- Dictation inside the iOS keyboard, with no app switch.
- An iOS keyboard for typing too, laid out like Apple's, so there is no need to switch back.
- Nodes on Linux and macOS, reached over Tailscale.
- An ordered node list. If one stops mid-dictation, the next takes over.
- Mac app with dictation, AI Compose and history regeneration.
- Linux and Android clients, contributed by Gabriel.

## 1. Trust it every day

**Goal:** a week with Kylian as the only dictation keyboard, without losing a dictation.

- [ ] Recover the microphone by itself after calls, headphone changes, locking and app switches. (M)
- [ ] Keep a failed dictation in memory and offer Retry, instead of dropping it. (S)
- [ ] Replace developer wording such as "WebView Hack" and hide the diagnostics. (S)
- [ ] Remove what App Review is likely to reject: private API use and buttons that open the app. (S)
- [ ] Fix whatever the week turns up.

## 2. Work without a node

**Goal:** dictation works in airplane mode, and for someone with no server.

- [x] Experiment: Apple's on-device speech recognition runs from inside the keyboard. On an
      iPhone 17 the text arrives about 0.1 s after speech ends, using at most 32 MB of memory.
- [x] Add "This iPhone" to the node list. It is first by default, because it is the fastest and
      works offline. It needs iOS 26 and an iPhone 12 or later.
- [x] Add Parakeet Ultra as a second model on the phone: 25 languages, even mixed in one sentence.
      In the keyboard of an iPhone 17 it peaks at 66 MB of the 185 MB limit. It is a 632 MB
      download and needs an iPhone with 8 GB of memory.
- [x] Let the user list the languages they speak, and prefer what knows all of them.
- [x] Learn from corrected words, after asking.
- [ ] Compare both models on real voices. So far only synthetic ones were tested. (S)
- [ ] Measure what each model costs in battery. (S)

## 3. TestFlight

**Goal:** learn how Apple treats in-keyboard recording before building much more on it.

- [ ] Settle the name and license. Changing the app's ID later makes everyone start over. (S)
- [ ] Short first-run setup for the microphone, keyboard, Full Access and an optional node. (M)
- [ ] Privacy policy and review notes that explain the recording method openly. (S)
- [ ] Submit for external testing.

**Decision point:** if Apple rejects the recording method, Kylian ships as a build-it-yourself
app, and stages 4 to 6 continue unchanged.

## 4. AI on the phone

**Goal:** the keyboard can write and edit, not only transcribe.

- [x] Nodes report what they can do, so AI work goes to one that has a language model. Plain
      dictation keeps using the first node. (M)
- [x] AI Compose from the keyboard: "write an email saying I'm running late". On the phone it
      uses the language model in Apple Intelligence; on a computer, Ollama. (M)
- [x] The same in the Android app, with a model it downloads (Gemma 4 E2B), because apps
      can only use Google's built-in one on newer phones. (M)
- [ ] Edit by voice: select text and say "make this shorter". See milestone 03. (M)
- [ ] Custom writing styles, replacing the ones that currently change nothing. See milestone 04. (M)

If no node can do the AI step, the plain transcript is still inserted.

## 5. One product across devices

**Goal:** the Mac app and the iPhone app feel like the same thing.

- [ ] The Mac app uses the same node list, so it works without its own local setup. (L)
- [ ] The Mac app can turn that Mac into a node with one switch, replacing the LocalWhisper
      server. Covers most of milestone 06. (L)
- [ ] Bring the dictionary and filler-word removal to the Mac. Replaces milestone 05. (M)

## 6. Easy for other people

**Goal:** someone with Tailscale goes from GitHub to dictating in 15 minutes.

- [ ] Published node images and downloads, so nobody has to compile anything. (M)
- [ ] The node prints a QR code that adds it to the phone. (S)
- [ ] Optional hosted providers with your own API key, for people with no node. Off by default,
      and clear about audio leaving your devices. (M)
- [ ] Signed Mac download. See milestone 07. (L)

## Later

- Node lists and on-phone transcription in the Android app, using the same node API.
- Separate repositories under a GitHub organization, once the node API stops changing.
- Sync of history and dictionary between devices.
- Text appearing while you speak.

## Not planned

Accounts, telemetry, storing audio, or a Kylian-run cloud service.
