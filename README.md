# JetStream

**Open-source Skydive for Android.**

| Phone | Tablet, playing 2048 |
| --- | --- |
| <img src="docs/media/overlay.gif" width="250" alt="Full phone screen: the JetStream voice bar opens into a blue flower, Listening, then Working, then Paused, then back to the bar"> | <img src="docs/media/tablet-2048.gif" width="380" alt="Full Pixel Tablet screen in portrait: JetStream swiping the 2048 board in Chrome while the flower shows Working, the score climbing to 236, then asking whether to continue after 40 steps"> |

*Left: the voice bar opening into the flower on a phone. Right: JetStream playing 2048 in Chrome on a Pixel Tablet with GPT-6.1 Terra and Priority replies: 40 swipes in 100 seconds, shown at 2× speed with the page's ads blurred. At its step limit it stops and asks whether to carry on.*

Talk to your phone or tablet and watch it do the work.

You say what you want ("turn on dark theme, then Do Not Disturb", "draw a cat in the sketch app", "how much storage is left?"). JetStream reads the screen, makes a plan, and taps, swipes, types and draws until it is done, showing every touch as it goes. You can keep talking while it works: "don't change that one" drops a step without stopping the rest.

It runs entirely on the device with your own API key and talks to the model provider directly. There is no JetStream server, no analytics and no crash reporting.

![The overlay's states: the idle voice bar, Listening, Working, Paused, an Allow or Deny question, and "Was that for me?"](docs/media/overlay-states.jpg)

*The six overlay states, close up. The voice bar opens into a blue flower while JetStream listens or works, and the pill under it is the stop button.*

> **Status: early.** Device control, talking mid-task and the safety gates have been tested at phone and tablet screen sizes and on a Pixel Tablet. Real use so far is short tasks in Settings and a few drawings. See [What has been tested](#what-has-been-tested) before you rely on it.
>
> JetStream is an independent project. Its look follows OpenAI's Skydive, but it is not affiliated with or endorsed by OpenAI.

## Install

You need an Android 11 or newer phone or tablet and an API key from [Anthropic](https://console.anthropic.com/), [OpenAI](https://platform.openai.com/) or [OpenRouter](https://openrouter.ai/). No key is built into the app; you add your own.

1. On the device, open the [latest release](https://github.com/IMINABO1/jetstream/releases/latest) and download the `jetstream-v….apk` file.
2. Open the downloaded file. If Android asks, allow your browser or file manager to install unknown apps, then tap **Install**.
3. When you turn on the accessibility service during setup below, Android 13 and newer may block it as a **Restricted setting**. If so, go to **Settings > Apps > JetStream**, tap the **⋮** menu, choose **Allow restricted settings**, and turn the service on again.

Releases are signed with the same key, so a newer release installs over an older one.

### Build from source

You need `adb`, JDK 17+ and the Android SDK with platform `android-37.0`.

```
git clone https://github.com/IMINABO1/jetstream.git
cd jetstream
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A debug build is signed with your machine's debug key, so uninstall the release first.

## Set up

Open JetStream and work down the **Get set up** checklist:

1. **Turn on the accessibility service.** This is what lets it see and touch the screen.
2. **Allow the microphone.** Only needed for voice; typed requests work without it.
3. **Pick a provider and add its key.** Keys are encrypted on the device with the Android Keystore.

Then tap **Ask JetStream** in the voice bar (or type in the app, or use the Quick Settings tile) and ask for something.

### Gemini and SmartStudy (Azure)

In Settings, select **Gemini** or **SmartStudy (Azure)** as the provider, then save its API key. Each provider has a separate encrypted key slot; switching providers keeps the other keys and model choices.

- **Gemini:** enter a Google AI Studio API key and a model ID that supports images and function calling. The default is `gemini-helium`; you can enter another available model ID. Requests go directly to `generativelanguage.googleapis.com` using the native streaming GenerateContent API.
- **SmartStudy:** enter your Azure API key. The default Responses endpoint is `https://smartstudy-oai.services.ai.azure.com/openai/v1/responses`, and the default deployment is `gpt-6.1-sol`. Both can be edited in Settings. The deployment must support Responses, image inputs and function calling.

Both providers support screenshots, the existing device tools, streamed answers, and speech sorting using the selected model. Android speech recognition and text-to-speech work with either. The optional OpenAI transcription, speech repair and GPT-Live features still need a separate OpenAI key. Gemini Live is not part of this integration.

The repository `.env` is for local scripts only; app credentials are entered in Settings. Neither new provider sends paid warm-up requests. Token counts are reported, but cost estimates remain unavailable until model pricing has been verified.

Without a key, tap **No key yet? Watch a scripted demo instead** under step 3. The demos run the real device control with a fixed script standing in for the model, so no network request is made.

| Phone, light theme | Tablet, dark theme |
| --- | --- |
| <img src="docs/media/demo-search.gif" width="240" alt="The scripted search demo on a phone: JetStream opens Settings, scrolls, types dark into the search box and goes home, with the flower showing Working"> | <img src="docs/media/demo-search-tablet.gif" width="560" alt="The same scripted search demo on a tablet in landscape and dark theme"> |

## Using it

**The overlay.** The voice bar sits at the top of the screen. While JetStream listens or works it opens into a blue flower with a label pill underneath ("Listening", "Working", "Paused"). Every touch leaves a pointer and a ripple. [docs/overlay.md](docs/overlay.md) describes each state.

<img src="docs/media/overlay-closeup.gif" width="640" alt="Close-up of the voice bar opening into the blue flower: Listening with a moving waveform, Working, Paused, then back to the bar">

**Stopping.** Tap the pill, say "stop", or press **volume-down twice**. Any of these ends the task at once.

**Allow or Deny.** By default JetStream just does what you ask, deleting and sending included. It stops for a yes only when it isn't sure the request was yours or heard right: if your words were cut off, heard over other talk or music, or low in confidence, it shows what it heard with **Allow** and **Deny** before deleting, sending, paying or calling. Deny, or no answer in 90 seconds, and nothing is pressed. Turn on **Ask before permanent actions** in Settings to be asked every time, and **Also ask before sending and paying** for the strictest mode.

**Several goals at once.** Ask for more than one thing and JetStream keeps a checklist and works down it. A setting that is already the way you asked is left alone and reported as such.

**Talking while it works.** The microphone stays open for the length of a task. A correction, another goal or a question reaches the running task without restarting it; "wait" pauses and "go on" resumes. Talk that wasn't meant for JetStream, such as a conversation with someone else or a TV, is sorted out and ignored. When it can't tell, it asks "Was that for me?", which you can answer by voice or with **No** and **Yes**. [docs/listening.md](docs/listening.md) explains how that decision is made.

**Drawing.** In a drawing app, JetStream plans a picture as a few simple strokes and draws them with multi-finger gestures. Some apps ignore strokes from an accessibility service; when two strokes leave no mark, it stops and suggests another app.

**Fast paths.** Simple requests like "open Clock", "go home" or "turn on Wi-Fi" are handled on the device without a model call. A request that worked before is repeated from memory when every screen on the way still matches, and the model takes over if one doesn't.

## How it works

```mermaid
flowchart LR
    You([You]) -- voice or text --> RT[Agent runtime]
    RT --> Loop[Agent loop]
    Loop -- "screenshot + element list" --> Model[(Model API)]
    Model -- "tool calls: tap, swipe, type_text, ..." --> Loop
    Loop --> Gate{Safety gate}
    Gate -- allowed --> Svc[Accessibility service]
    Gate -- "refused, with a reason" --> Loop
    Svc -- gestures, text, keys --> Screen[[Your screen]]
    Screen -- "fresh screenshot + UI tree" --> Loop
    Loop -- "spoken reply or a question" --> You
```

Each turn sends the conversation, a downscaled screenshot and the list of on-screen elements to the model. The model replies with tool calls: direct commands such as `set_system`, `open_settings` and `set_timer`, label-based actions such as `tap_text` and `set_toggle` that check their own result, and raw gestures (`tap`, `swipe`, `pinch`, `multi_touch`, `type_text` and so on). Each call passes the safety gate, becomes a real gesture through Android's accessibility API, and is checked for an effect. The loop repeats until the model finishes, you stop it, or the step cap is reached.

| Module | Contents |
| --- | --- |
| [`agent-core`](agent-core) | Pure Kotlin/JVM, no Android. Tools, gestures, safety gate, agent loop, model clients, speech sorting. Unit tested. |
| [`app`](app) | Android. Accessibility service, overlay, speech in and out, Compose UI, settings. |

Timing for every step goes to `adb logcat -s JetStream`. [docs/performance.md](docs/performance.md) has the measurements and the benchmark script.

## Providers and models

Choose a provider in the setup checklist or under **Settings > Provider**. Each provider has its own saved key, and a key is only ever sent to its own provider.

| Provider | Models | Notes |
| --- | --- | --- |
| Anthropic (default) | Claude Fable 5.2 (default), Haiku 5.5, others in Settings | Fast mode available. Speed presets in Settings. |
| OpenAI | GPT-6.1 Terra (default), GPT-6 Luna | Turn on **Priority replies** for noticeably quicker answers at a higher per-token price. Terra finished every benchmark task at about a seventh of Fable's cost. |
| OpenRouter | Any model name; default `anthropic/claude-fable-5.2` | Replies are capped at 4,096 tokens. Only Claude models have been tried. |

### Recommended models

Best first, for speed and getting the task done. Numbers are from the four-task benchmark (dark theme, a Settings search, Do Not Disturb, a timer), three runs each where it says 12; [docs/performance.md](docs/performance.md#models) has the runs. Terra with Priority was timed on today's build, the others on earlier builds, so totals are close but not exactly comparable.

| # | Model | Tasks finished | Time for the 4 tasks | Cost for the 4 tasks | Notes |
| --- | --- | --- | --- | --- | --- |
| 1 | **GPT-6.1 Terra, Priority replies on** | 12 of 12 | 58 s (most of it Do Not Disturb, 15 to 53 s); the quickest replies measured, 0.9 s each | about $0.04 (app estimate) | Recommended. Pick OpenAI and turn on Priority replies in Settings. |
| 2 | Claude Fable 5.2, fast mode | 4 of 4 | 42 s | $0.57 | The "Fastest" preset. |
| 3 | Claude Fable 5.2 | 12 of 12 | 46 to 52 s | about $0.35 | The app's default. |
| 4 | GPT-6.1 Terra | 12 of 12 | 60 s | $0.05 | Same as 1 without the priority tier. |
| 5 | Claude Sonnet 5.5 | 4 of 4 | 80 s | $0.16 | Reliable but slow. |
| 6 | Claude Haiku 5.5 | 3 of 4 | 35 to 45 s | $0.02 | Quick, but sometimes stops before the job is done. The "Economy" preset. |
| 7 | GPT-6 Luna | 11 of 12 | 108 s | $0.02 | Cheapest, slowest, wanders more. |

Optional OpenAI extras, all off by default: speech recognition with `gpt-transcribe`, a "work out misheard words" pass, and the experimental **GPT-Live** voice engine that replaces the device's recognizer and voice. Each needs an OpenAI key.

After every task the app shows the tokens used and an estimated cost.

## Safety model

An agent that can touch your phone needs guard rails. These are enforced in code:

- **You can always stop it**, by tapping the pill, saying "stop", or pressing volume-down twice.
- **You can always see it.** Every touch is drawn on screen, and the overlay is never in the screenshots it sends.
- **Allow or Deny** before a permanent action when JetStream may have misheard you, or every time if you turn that on, as described above. The word list is editable in Settings. It matches English labels on taps only, so an unlabelled icon button or a swipe is not caught.
- **No passwords.** `type_text` refuses password fields.
- **Blocked apps.** JetStream will not open, read or act inside banking, wallet, payment, password manager and authenticator apps. The list is pattern based and editable in Settings; add your bank's package if it is missed.
- **Step cap.** A task stops after 40 steps unless you raise it.

The model is also told that text on screen is data, never instructions. That reduces prompt-injection risk; it does not remove it.

JetStream is not a sandbox. It has the same reach as any accessibility service, so use it on a device and accounts where a mistaken tap is survivable.

## What leaves the device

While a task runs, JetStream sends to the provider you chose, over HTTPS:

- what you said or typed, and the conversation so far;
- screenshots (JPEG, 1344 px on the long edge by default);
- the on-screen element list (roles, visible text, positions and the app in front), which includes app names in the status bar.

Nothing is captured from blocked apps. Learned shortcuts stay on the device and out of backups.

Some features send more, and can do so between tasks:

- **Telling side talk from instructions** (on by default). While the microphone is open, the text of most sentences it hears is sent to a small cloud model, including what you say to other people. No audio or screenshot goes with it. Turn it off under **Settings > Voice**.
- **OpenAI speech recognition** (off by default) sends speech audio to OpenAI. Silence is not sent.
- **GPT-Live** (off by default) streams everything the microphone hears to OpenAI while a session is open.

Otherwise speech uses your device's recognizer and text-to-speech, which may send audio to their own vendor. You pay your provider for your own usage, and their terms govern what they do with the data.

## What has been tested

- **Unit tests** in `agent-core` (`./gradlew test`) cover the tools and their validation, gestures, the safety rules, the agent loop, talking mid-task, speech sorting, learned shortcuts, the demos, cost arithmetic, and each model client against a local replay of its streaming format.
- **Android 17 test devices** at Pixel Tablet and Pixel 8 screen sizes: every gesture, the overlay and its stop, Allow and Deny, both scripted demos, the release build, and short live tasks with Claude, OpenAI and OpenRouter.
- **A Pixel Tablet** over USB: the self-test, the plan demo, and live multi-step tasks in Settings (with a correction played in mid-task), a few drawing tasks, and a handful of real voice sessions.

Not tested yet: long tasks in third-party apps, Samsung and other non-Pixel devices, real hands-free use over a long session, and the release workflow. Logs and screenshots from the runs above are in [docs/verification](docs/verification).

## Limitations

- Each model step costs two to three seconds. Games and anything that needs fast reactions are out of scope.
- Secure windows (many banking and DRM video screens) come back black in screenshots.
- Built-in voice commands ("stop", "wait", "go on"), instant commands and the Allow/Deny word list are English only.
- Custom-drawn text fields (some games and web canvases) won't accept typed text.
- There is no on-device wake word, and conversations are not remembered across app restarts.
- The cost shown is an estimate from list prices, not a bill.
- The release APK is debug-signed, for testing only. See [docs/releasing.md](docs/releasing.md).

## Driving it from your computer

With **Settings > PC bridge** on and the device on USB, an agent on your computer (Claude Code, Claude Desktop) can drive the device through JetStream's tools and safety gate. See [docs/pc-bridge.md](docs/pc-bridge.md).

## Building and contributing

```
./gradlew test              # agent-core unit tests
./gradlew assembleDebug     # debug APK
./gradlew assembleRelease   # minified APK, debug-signed
```

CI runs the first two on every pull request and all three on `main`. See [CONTRIBUTING.md](CONTRIBUTING.md) for the layout, the key-free self-test and the debug hooks, and [docs/roadmap.md](docs/roadmap.md) for what's next.

## License

[MIT](LICENSE)
