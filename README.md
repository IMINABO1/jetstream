# JetStream

**Talk to your Android phone or tablet and watch it work.**

JetStream is an open-source voice and screen agent for Android, powered by Claude. You say what you want ("turn on dark theme, then Do Not Disturb", "how much storage do I have left?"), and JetStream looks at the screen, makes a plan, and taps, swipes, pinches and types until it is done, while you watch every touch. You can keep talking while it works: "don't change that one" drops a step without stopping the rest. It runs on the device, uses your own Anthropic API key, and talks to Anthropic directly: there is no JetStream server.

![JetStream working through a three-item plan on a Pixel Tablet emulator: it turns on dark theme through Settings search, is told "don't change that one" and skips Do Not Disturb, and finds auto-rotate already on](docs/media/plan-demo.gif)

*The key-free scripted plan demo on a Pixel Tablet emulator. The touches, the screen reading, the checklist and the handling of the interruption are real. The steps and sentences are a fixed script, not Claude, and the "voice" is simulated by the demo because an emulator has no microphone.*

| Heard mid-task | The transcript afterwards | Allow or Deny before a risky button |
| --- | --- | --- |
| ![Quick Settings with the pill showing the sentence it heard and the plan under it](docs/media/plan-demo-heard.png) | ![The JetStream transcript showing the simulated voice, the skipped item and the finished plan](docs/media/plan-demo-transcript.png) | ![The pill asking to allow pressing Remove key](docs/media/confirm-gate.png) |

> **Status: early.** Device control, the scripted demos, talking mid-task and the safety gates work on emulators. Claude has driven it for real on an emulator and on one physical Pixel Tablet, a handful of short tasks in Settings, and never by actual voice. See [What has been tested](#what-has-been-tested) before you rely on anything here.

## 60-second quickstart

You need a device or emulator on Android 11 or newer, `adb`, a JDK (17+), the Android SDK with platform `android-37.0`, and an [Anthropic API key](https://console.anthropic.com/) (or an [OpenRouter](https://openrouter.ai/) key, see [Providers](#providers)).

```
git clone https://github.com/IMINABO1/jetstream.git
cd jetstream
echo "sdk.dir=/path/to/Android/Sdk" > local.properties
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open JetStream and work down the **Get set up** checklist:

1. **Turn on the JetStream accessibility service.** This is what lets it see and touch the screen.
2. **Allow the microphone.** Only needed for voice; typed commands work without it.
3. **Add your API key.** Anthropic by default; tap "Use OpenRouter" to use an OpenRouter key instead. It is encrypted on the device with the Android Keystore.

Then tap the mic on the floating pill (or type in the app, or add the **Ask JetStream** tile to Quick Settings) and ask for something. When a task ends, the transcript shows the tokens it used and a rough cost. To stop it at any moment, press **STOP** on the pill, say "stop", or press **volume-down twice**.

### Several goals, and talking while it works

Ask for more than one thing and JetStream keeps a checklist, shown under the pill and in the app, and works down it without waiting for you between items. A setting that is already the way you asked is left alone and reported as such, and it goes straight to the settings page that holds a switch instead of browsing to it.

After you tap the mic, the microphone stays open for the length of the task ("Keep listening while working" in Settings, on by default). What you say reaches the running task; it is not restarted.

- While you are mid-sentence, the next action waits.
- If Claude's reply is still arriving when you finish, that reply is thrown away and the request is sent again with your sentence added. Actions it had already asked for but not started are skipped.
- **"stop"** ends the task and **"wait"** pauses it until **"go on"** or "continue". These act at once, on the device, and only when they are the whole sentence. English only.
- Everything else is for Claude to interpret: a correction ("don't change that one" skips that item and carries on), another goal, a question, or talk that was not meant for it, which it is told to ignore.

JetStream does not listen while it is speaking, so it does not hear itself.

**Talking to someone else.** The microphone can stay open between tasks too ("Keep listening until I pause" in Settings). JetStream decides for each sentence whether it was meant for it. Plain commands such as "turn on dark mode", and anything that starts with "Hey JetStream", start at once. A small, quick model sorts the rest ("Tell side talk from instructions" in Settings):

- Talk with other people, thinking aloud and a television are dropped. They start nothing and answer nothing.
- When JetStream cannot tell, the pill shows your words and asks "Was that for me?" with **No** and **Yes**.
- During a task, only a correction or "stop" interrupts the request in flight. A simple question about progress is answered on the spot. Anything doubtful is passed on to the main model, never dropped.

Saying the name is never required. A spoken request is acknowledged with "On it" straight away. [docs/listening.md](docs/listening.md) explains the decisions, and a voice check that is built but waits for a speaker model.

**What you see.** By default the pill and the app show what JetStream is doing, not a transcript: no text of what it heard, no reply text, no checklist. Questions it asks you, the confirmation before a delete, and errors are always shown as well as spoken. "Show text" in Settings brings the transcript, replies and checklist back.

**Direct controls.** Do Not Disturb and brightness can be set instantly once you allow them under Settings > Direct controls (two standard Android permission screens: Do Not Disturb access, and "modify system settings"). Without them JetStream does the same things on screen, more slowly. Volume, flashlight, media keys and the clipboard need no permission.

**GPT-Live voice engine (optional, experimental).** Settings > Voice engine > GPT-Live replaces the device's recognizer and voice with OpenAI's `gpt-live-1.1`: your voice goes into a speech model as audio, it answers in speech, decides what is a request and hands that to the agent, and speaks the result. It needs an OpenAI key and sends all microphone audio to OpenAI while the session is open. It has been tested with recorded speech only, never with a person talking to a device; see [docs/performance.md](docs/performance.md).

### No API key yet? Watch the scripted demos

Under step 3, tap **No key yet? Watch a scripted demo instead** (or pick the Demo engine in Settings).

- **Run the plan demo** takes the request "turn on dark theme, turn on Do Not Disturb, and turn on auto-rotate". For each one it opens Quick Settings and reads whether there is a tile and whether it is already on; where there is no tile it falls back to Settings search. Partway through, a simulated voice says "Okay, don't change that one", and it skips the item in hand and goes on to the next. It leaves the settings it changed switched on.
- **Search demo** is a shorter tour: it opens Settings, scrolls, finds the search box by reading the screen, types "dark" and reads the results.

Both are **scripted, not AI**. A fixed script stands in for Claude, no network request is made, and whatever you type or say in demo mode runs the plan demo. The script decides nothing clever: the order of work and every sentence are fixed, and the "correction" is matched on a few English words. What the demos do prove is the plumbing underneath, which is the same code a real task uses: the script receives the same screenshot description Claude would and answers with the same tool calls; it finds targets and reads on/off state from the live element list, never from fixed coordinates; and the interruption goes through the same speech path as the recogniser. With an API key, the planning and the understanding come from Claude. The demos are written for stock Android in English; elsewhere they mark the items they cannot find as failed.

![The search demo: JetStream opening Settings, scrolling, finding the search box, typing "dark" and going home](docs/media/demo.gif)

Debug builds also have a key-free self-test under Settings, "Run device self-test". [CONTRIBUTING.md](CONTRIBUTING.md) has the adb version of both.

## How it works

```mermaid
flowchart LR
    You([You]) -- voice or text --> RT[Agent runtime]
    RT --> Loop[Agent loop]
    Loop -- "history + screenshot + element list" --> Claude[(Claude API)]
    Claude -- "tool calls: tap, swipe, type_text, ..." --> Loop
    Loop --> Gate{Safety gate}
    Gate -- allowed --> Svc[Accessibility service]
    Gate -- "refused, with a reason" --> Loop
    Svc -- gestures, text, keys --> Screen[[Your screen]]
    Screen -- "fresh screenshot + UI tree" --> Loop
    Loop -- "spoken reply or a question" --> You
```

One turn of the loop:

1. Your request goes to Claude with a screenshot and a list of on-screen elements (role, text, centre point).
2. Claude answers with tool calls, usually several in one reply. There are 26. Four are direct commands that touch no screen at all and report the state the device is left in: `set_system` (Do Not Disturb, flashlight, brightness, media, ring and alarm volume), `media_key`, `start_intent` (directions, a web search, sharing text, a new calendar event) and `set_clipboard`. Nine more act by name instead of by coordinates and check their own result: `open_app`, `open_settings` (jump to a settings page), `set_toggle` (put a switch in a state by its label, touching it only if needed), `tap_text`, `scroll_to_text`, `set_timer`, `set_alarm`, `open_url` and `finish`, which ends the task in the same reply when everything before it confirmed itself. The rest are `tap`, `double_tap`, `long_press`, `swipe`, `drag`, `pinch`, `multi_touch`, `type_text`, `press_key`, `wait`, `screenshot`, `ask_user` and `update_plan`. Inputs are validated on the device.
3. Each call passes the safety gate, then becomes a real gesture through Android's accessibility API. Coordinates are in screenshot pixels and are scaled to the display.
4. JetStream waits for the screen to stop changing, sends back the results with **one** fresh screenshot and element list, and the loop repeats until Claude finishes, you press STOP, or the step cap (40 by default) is reached. If an action in a reply fails, the ones after it are not run.

A few requests never reach the model at all: "open Clock", "go home", "go back", turning Do Not Disturb or the flashlight on or off, and turning dark theme, Wi-Fi, Bluetooth, airplane mode, location or battery saver on or off are carried out on the device at once ("Instant commands" in Settings). If the device does not have what such a command expects, the request goes to Claude as usual.

A request that worked before is repeated without the model. JetStream saves the actions of a run that succeeded, and when you make the same request again in the same app it repeats them, as long as every screen on the way is the one that it expects. If one differs, Claude takes over from there. Each repeated action passes the same safety gate. [Learned shortcuts](docs/performance.md#learned-shortcuts) lists what is checked and what is never saved. You can turn this off or forget everything that was learned in Settings. It has not been tried on a device yet.

Every task ends with a line saying where its time went (model, reading the screen, acting, waiting for the screen), and `adb logcat -s JetStream` has the same per step with token counts. [docs/performance.md](docs/performance.md) has the measurements, the benchmark script and what each change bought.

You can talk over it: speaking or typing while a task runs is injected into the same task as a redirect.

The code is split in two:

| Module | Contents |
| --- | --- |
| [`agent-core`](agent-core) | Pure Kotlin/JVM, no Android. Tools, gestures as data, coordinate scaling, safety gate, agent loop, Claude client. Unit tested. |
| [`app`](app) | Android. Accessibility service, floating pill and touch ripples, speech in and out, Compose UI, settings. |

The Claude client uses the official [`anthropic-java`](https://github.com/anthropics/anthropic-sdk-java) SDK with streaming, prompt caching and a manual tool loop. The default model is `claude-fable-5-2`; you can pick another in Settings, along with effort (default low, for speed), fast mode, screenshot size and the step cap.

## Safety model

An agent that can touch your phone needs guard rails. These are the ones in the code today:

- **You can always stop it.** STOP on the pill, or volume-down twice.
- **You can always see it.** Every touch draws a ripple, and the pill shows what the agent is doing.
- **Screen content is treated as untrusted.** The system prompt tells Claude that text in screenshots, web pages, messages and notifications is data, never instructions. This reduces prompt injection risk; it does not eliminate it.
- **By default it asks only before deleting.** JetStream does what you say without checking in: it sends the message, posts, changes the setting. The exception is destroying something. Before a tap lands on a control labelled delete, remove, erase, clear all, clear data, clear storage, uninstall, factory reset or empty trash, JetStream stops and shows **Allow** and **Deny** on the pill, and reads the question aloud if "Speak replies" is on. Anything that starts with "no" or "don't" refuses, in any voice. Allowing takes a tap, because an open microphone also hears "yes" said to someone else. Deny, or no answer in 90 seconds, and the tap is not made. This is enforced in code ("Confirm before deleting" in Settings, where the word list is editable), and Claude is told to ask first for the same actions. Its limits: the words are English only, a button with an icon and no accessible label is not caught, and neither is a swipe, drag or long press. One Allow covers one press: a second delete button in a follow-up dialog asks again.
- **A check before sending only when it may have misheard you** is another switch, off by default: "Check before sending when unsure what it heard". When the words behind a task were cut short, joined from two halves, taken from the recognizer's draft or given low confidence, JetStream stops before a button labelled send, post, publish, share or call and shows what it heard; a clearly heard or typed request goes straight through. Tried once on an emulator, with a request played in as two halves, where it stopped before "Send SMS". Whether it fires at the right times with a real voice is not known.
- **Working out misheard words** is a third switch, off by default: "Work out misheard words". While idle or while a question waits, a small OpenAI model is asked, alongside the sorting and not in place of it, to write the sentence as it was most likely said. Besides the sentence it is sent the names of your installed apps, the short names on screen and in recent requests, and the recognizer's other readings. A corrected request that would message or call someone is shown first, and counts as doubtful hearing for the check above. Measured only on sentences written to resemble the errors of one real session, not on a voice: see `scripts/triage_eval.py --repair`.
- **A stricter mode is one switch away.** "Also ask before sending and paying" adds send, post, share, pay, buy, order, subscribe, submit and similar words to that stop, holds the enter key when such a button is on screen, and tells Claude to ask before sending, buying, sharing personal data, changing security settings and granting permissions. It is off by default. If other people will use your build, or the device holds accounts where a wrong message matters, turn it on.
- **No passwords.** `type_text` refuses password fields. This one is enforced in code.
- **Blocked apps.** JetStream will not open, look at or act inside apps whose package matches a block list (banking, wallets, payments, password managers and authenticators by default; editable in Settings). Also enforced in code. The default list is pattern based and will miss some apps: add your bank's package name if it does not contain "bank".
- **Step cap.** A task stops after 40 steps unless you raise the limit.

JetStream is not a sandbox. It acts with the same reach you give any accessibility service. Use it on a device and account where a mistaken tap is survivable.

## Providers

JetStream talks to a model through one of three services. You choose in the setup checklist or under Settings > Provider, and each has its own saved key, so a key is never sent to another service. Claude through Anthropic is the default; OpenAI's GPT models are the third option, described below the table.

| | Anthropic (default) | OpenRouter |
| --- | --- | --- |
| Requests go to | `api.anthropic.com` | `openrouter.ai`, which forwards them to a model host and bills you |
| Key | `sk-ant-…` from [console.anthropic.com](https://console.anthropic.com/) | `sk-or-…` from [openrouter.ai](https://openrouter.ai/) |
| Model | pick from the list in Settings | any name from [openrouter.ai/models](https://openrouter.ai/models); default `anthropic/claude-fable-5.2` |
| Cost line after a task | an estimate from list prices | the amount OpenRouter reports |
| Not available | | fast mode and automatic refusal fallbacks |

**OpenAI, directly.** Requests go to `api.openai.com` (the Responses API) with an `sk-…` key from [platform.openai.com](https://platform.openai.com/). Models: `gpt-6.1-terra` (default) and `gpt-6-luna`. Same tools, same safety rules. On the four benchmark tasks Terra got every one right at about a seventh of Fable's cost and was about 15% slower in total, because it takes one action per reply; Luna is cheaper again and missed one task in twelve. Numbers are in [docs/performance.md](docs/performance.md). Fast mode and refusal fallbacks are Anthropic-only.

OpenRouter serves Anthropic's own message format, so the same client is used for both. Only Claude models have been tried. OpenRouter refuses a request unless your balance could cover its largest possible reply, so JetStream caps replies at 4,096 tokens there; a long answer at high effort can be cut short.

## What leaves the device

While a task is running JetStream sends to the provider you chose (`api.anthropic.com` by default, `openrouter.ai` or `api.openai.com` if you selected one of those) over HTTPS:

- what you said or typed, and the conversation so far;
- screenshots (JPEG, downscaled; 1344 px on the long edge by default);
- the list of on-screen elements: roles, visible text, content descriptions and positions, plus the package name of the app in front. This includes the status bar, so the names of apps with a notification icon showing are part of it.

Learned shortcuts stay on the device and out of backups. They hold your request, the text that was typed and the labels that were tapped. If a repeat stops halfway, or you make another request after one, what was repeated is sent to the provider as part of the conversation.

Each API key goes only to its own provider. With OpenRouter, both OpenRouter and the model host it picks receive all of the above. Nothing is captured from blocked apps, and JetStream does not type into password fields. There is no JetStream backend, no analytics and no crash reporting.

Two features send more, and can do so when no task is running:

- **Telling side talk from instructions** (on by default). **While the microphone is open, the text of most sentences it hears is sent to a cloud model, including what you say to other people and what other people say.** That is how JetStream finds out that they were not meant for it. Each sentence goes without sound or a screenshot. During a task the request, the plan and the current status line go with it. The status line can hold the start of a reply. Between tasks your last three requests and replies from the past five minutes do, and the question if one is waiting. The model is Claude Haiku with an Anthropic key, GPT-6 Luna with an OpenAI key, or Jev through OpenRouter if you pick it and have an OpenRouter key saved. Some sentences are settled on the device and not sent: "stop" at any time, anything said while a delete waits, most murmurs, and plain commands heard between tasks. Turn it off under Settings > Voice and nothing is sent to be sorted: during a task every sentence goes to the main model, and between tasks JetStream acts on "Hey JetStream" and plain commands and asks "Was that for me?" about the rest.
- **The GPT-Live voice engine** (off by default; Settings > Voice engine). While a GPT-Live session is open, **everything the microphone hears is streamed to OpenAI**, not only requests, and OpenAI bills the minutes to your OpenAI key. The screen is still sent only to the provider you chose for the agent. Tap the mic again or press STOP to end the session.

Speech that is dropped is not kept, shown or sent to the main model. Only debug builds write the words to the log. With "Show text" on, the pill shows words while they are being heard.

A voice profile, once a build can make one, never leaves the device. It is encrypted, kept out of backups and never logged, and no recording is kept. See [docs/listening.md](docs/listening.md#the-profile).

Speech recognition and text-to-speech otherwise use whatever engines your device provides. Depending on the device, the recogniser may send audio to its own vendor (for example Google); that is outside JetStream's control. JetStream asks the recognizer for several readings of each phrase with its confidence, tells it which words to expect (the wake phrase, your installed apps, short labels on screen and names from your recent requests; with on-device recognition this list stays on the device, and with the default recognizer it goes wherever the audio goes), and under **Speech language** lets you pick which of the recognizer's kinds of English it listens for. Whether a recognizer uses the expected words is up to it, and this has not been measured with anyone's voice. A phrase ends after a pause you can set (1.5 s by default), counted from the last new word or the last sound of a voice, so stopping to think does not cut a request in two; a phrase that still ends on a word like "and" or "to" waits up to four seconds for its other half. When a voice was heard and no words came of it, JetStream says it did not catch that.

You pay the provider for your own API usage, and their terms (and, with OpenRouter, the model host's) govern what they do with the data.

## What has been tested

Being exact about this matters more than sounding finished.

**Unit tested** (`./gradlew test`, 273 tests in `agent-core`): tool schemas and input validation, coordinate scaling, gesture building, the blocked-app and password rules, the confirmation gate, the agent loop (step cap, cancel, redirect, history), the plan tool, talking mid-task (hold while speaking, cancel and resend, skipping the rest of a batch, stop, wait and go on, a correction that skips one plan item, talk that is ignored), learned shortcuts (what is saved, repeated, handed to the model and dropped), both scripted demos, usage and cost arithmetic, the Claude and OpenAI clients, deciding what was meant for JetStream while idle, during a task, and while a question or a delete waits, the voice check and its setup with a made-up speaker model, the direct commands, and the GPT-Live session against a mock server.

The Claude client is tested against **a local replay of the streaming format, not against Anthropic**: a three-step task end to end through the real SDK, plus thinking blocks, split tool-call JSON, pings, an error event mid-stream, a dropped connection, 401, 429, a refusal and a cut-off reply. That proves parsing and control flow. It does not prove the live API accepts the request.

**Run on emulators** (Android 17 / API 37, Pixel Tablet 2560x1600 and Pixel 8 1080x2400 profiles), with the model replaced by a fixed script that drives the real agent loop and accessibility service:

- screenshots, the on-screen element list and foreground-app detection;
- `open_app`, `swipe`, `pinch`, `press_key` back and home, on both profiles;
- on the tablet also `tap`, `double_tap`, `long_press`, `drag`, `multi_touch`, `type_text` into the Settings search box, and the notifications, quick settings and recents keys;
- the pill, the touch ripples, the STOP button and the volume-down double press;
- the search demo, on both profiles, started from the app's own buttons on the tablet;
- the plan demo on the tablet, from the app's button: dark theme really turned on through Settings search, Do Not Disturb left off after the simulated "don't change that one", auto-rotate read as already on, and the checklist updating on the pill;
- talking mid-task on the tablet, with sentences played in through a debug hook that enters at the recogniser's own callbacks: the next action waiting while a sentence was in progress, a reply discarded and re-sent, the rest of a batch skipped, and wait, go on and stop;
- the confirmation gate on the tablet: Deny left the button unpressed, Allow pressed it;
- saving an API key (stored encrypted), and a request with a deliberately invalid key reaching `api.anthropic.com` and coming back as a clear "key rejected" message;
- the minified release APK on the tablet: self-test, both demos and the invalid-key request all work;
- the Quick Settings tile starting the recognizer, and text-to-speech reporting that it started and finished an utterance. The emulator had no audio, so nothing was heard or understood.

**Run with Claude** (`claude-fable-5-2`, low effort) on the tablet emulator, in one conversation, requests sent as if typed:

- "turn on dark theme", then seven seconds in a sentence played through the speech path: "Actually, leave dark theme off. Turn on Do Not Disturb instead." Claude had opened Quick Settings; its next reply was discarded and re-sent with the sentence, and it turned on Do Not Disturb and left dark theme off. Both were confirmed from the system afterwards.
- "turn on dark theme" with no interruption: done through Settings in four actions, confirmed afterwards.
- The same request again: no action, and the reply "Dark theme is already on, so I've left it as it is." It had just done this in the same conversation, so this is weak evidence of checking the screen.
- The usage and cost line appeared after each task. The app's estimate for all of it, including the failed first attempt, was about $0.35.

The very first attempt failed on its second request: the API does not accept a screenshot inside a tool result that is marked as failed. That is fixed and covered by a test. [The log](docs/verification/pixel-tablet-live-claude.log) keeps the failure.

<img src="docs/verification/pixel-tablet-live-claude.png" width="640" alt="The JetStream transcript after the three live tasks, with Claude's replies and the usage lines">

**Run through OpenRouter**, once, on the tablet emulator: the same redirected "turn on dark theme" task completed, at $0.13 as reported by OpenRouter. The first attempt was refused for lack of credit against a large reply cap, which is why the cap is lower there. [Log](docs/verification/pixel-tablet-openrouter.log).

**Run on a physical Pixel Tablet** (Android 17), connected by USB, staying inside Settings, Quick Settings and the home screen:

- the key-free self-test passed, 6 of 6 steps;
- the scripted plan demo ran, with two honest differences from the emulator: this tablet's Settings search shows "Dark theme" without an inline switch, so the script marked that item failed, and it had to use Settings search for auto-rotate;
- with Claude, "turn on dark theme" was done in two actions from the Dark theme tile in Quick Settings;
- with Claude, "Turn on dark theme, turn on Do Not Disturb, and turn on auto-rotate", with "Okay, do not change Do Not Disturb" played through the speech path six seconds in: Claude kept a three-item checklist, found dark theme already on, skipped Do Not Disturb and turned on auto-rotate. All three were confirmed from the system afterwards.

Nobody spoke to the tablet: the sentence was injected. [Log](docs/verification/pixel-tablet-device.log).

<img src="docs/verification/pixel-tablet-device-live-claude.png" width="640" alt="The JetStream transcript on a real Pixel Tablet after the three-goal task: dark theme ticked, Do Not Disturb skipped, auto-rotate ticked">

Logs and screenshots from those runs are in [docs/verification](docs/verification).

| Pixel Tablet profile, mid-pinch | Pixel 8 profile, mid-swipe |
| --- | --- |
| <img src="docs/verification/pixel-tablet-pinch.png" width="520" alt="Settings on a tablet emulator with the JetStream pill showing Pinching and two touch ripples"> | <img src="docs/verification/pixel-8-swipe.png" width="200" alt="Settings on a phone emulator with the JetStream pill showing Swiping"> |

**Not tested yet:**

- **The live loop beyond a handful of short tasks.** Everything Claude has done here is listed above: settings toggles in stock Settings, on one emulator and one tablet. Longer tasks, other apps and the higher effort levels are untried. Expect prompt and timing tuning.
- **Voice, for real.** One sentence has been recognised on a Pixel Tablet. Nothing else has been spoken to it. The handling of what is heard is tested, the hearing is not.
- **Telling side talk apart, outside a task.** The rules are unit tested. How often the small model is right about idle speech and about answers has not been measured: the labelled sentences exist (`scripts/triage_set.json`) and no model has been scored on them. [docs/listening-test.md](docs/listening-test.md) is a script for trying it with people, a television and noise.
- **Recording beside the recogniser**, which the voice check needs. Android's documentation allows it for an accessibility service. No device has shown it.
- **Much of Claude's side of plans and interruptions.** A redirection and a "do not change that one" both worked. Talk not meant for it, a remark that lands mid-batch, and stop or wait during a live task have only been exercised with the scripted stand-in.
- **Physical devices other than one Pixel Tablet**, including the Galaxy S24 this is also aimed at. Samsung's One UI in particular may behave differently. The scripted demos are written for the stock emulator image in English and already miss one item on a real Pixel Tablet.
- Hands-free mode, `ask_user` round trips through the UI, answering the confirmation gate by voice, and the password-field and blocked-app refusals on a device (unit tested).
- Learned shortcuts, including the new lines in the app that read pictures and switch states. The build machine had no Android SDK, so only `agent-core` was built and tested.
- The release workflow, which only runs when a `v*` tag is pushed. No tag has been pushed.

**Speed, measured** (December 2026, details in [docs/performance.md](docs/performance.md)): on the real Pixel Tablet with Claude, "turn on dark theme" took 6.1 s through the model and 2.0 s as an instant command, and "open Settings and search for bluetooth" took 8.3 s. Turning Do Not Disturb on and off took 41.8 s, because that screen's main button has no accessible label. On the emulator the four benchmark tasks went from 73.8 s to about 46 s. Spoken requests were not timed: nobody spoke to the device.

## Driving it from your computer

With **Settings > PC bridge** on and the device on USB, an agent you already run on your computer (Claude Code, Claude Desktop) can use the device through JetStream's tools and safety gate. JetStream brings no model for this. See [docs/pc-bridge.md](docs/pc-bridge.md).

## Limitations

- **The live Claude loop has had only a first, short outing.** See above.
- Screenshots need Android 11+ (`minSdk 30`). A step that needs the model costs two to three seconds: see [docs/performance.md](docs/performance.md).
- Apps that mark windows as secure (many banking and DRM video screens) come back black.
- The agent hides its pill while taking a screenshot, so the pill flickers during a task. The accessibility screenshot API cannot leave one window out, so there is no clean fix yet.
- The confirmation gate matches English button labels only, and only taps and submits. See [Safety model](#safety-model).
- A two-finger pinch that starts inside a wide list row can be delivered by Android as a tap on that row. Pinch on content that zooms, not on lists.
- The GPT-Live voice engine has not been tried with a person speaking, or on a real device's speaker and microphone together; whether Android's echo canceller keeps it from hearing itself is unknown. It has no barge-in: the service sends no signal when you talk over it.
- Voice depends on the device's speech recogniser. There is no wake word running on the device, so most of what an open microphone hears is sent to a small cloud model to be told apart. That model makes mistakes. See [What leaves the device](#what-leaves-the-device). The name is recognised from text, in English spellings only. JetStream stops listening while it speaks, so you cannot talk over it. "stop", "wait" and "go on" are English only.
- A request is acted on after a pause of 1.5 seconds with no new words and no voice ("Act after a pause of" in Settings). It was 0.7 seconds of unchanged words, which cut people off when they stopped to think. A shorter pause is quicker and cuts in sooner; the pause has been tried in one real session only, at 0.7 seconds.
- The instant commands and the label-based tools match English wording and the labels stock Android uses. Where a device words things differently they fall back to the slower general route.
- Text entry uses the accessibility "set text" action on the focused field. Custom-drawn fields (some games, some web canvases) will not accept it.
- Games and anything needing fast reactions are out of scope; this is a look-then-act loop.
- No conversation memory across app restarts.
- The cost shown after a task is an estimate from list prices written into the code, not a bill.
- The release APK (about 42 MB, minified) is signed with a debug key. It is for testing, not for publishing; see [docs/releasing.md](docs/releasing.md).

## Roadmap

- Run and tune the live loop on real devices; record the demos in [docs/demo-script.md](docs/demo-script.md).
- A real signing key and a first tagged release.
- Better hands-free: a speaker model for the voice check, a wake word that runs on the device, barge-in while it is speaking.
- iOS, by driving a device through WebDriverAgent over USB, or AirPlay plus a HID pointer.
- Desktop (Windows, macOS, Linux).
- A browser extension.

The last three are plans, not code: nothing has been started. [docs/roadmap.md](docs/roadmap.md) has the detail.

## Building and contributing

```
./gradlew test              # agent-core unit tests
./gradlew assembleDebug     # the debug APK
./gradlew assembleRelease   # the minified APK, debug-signed
```

See [CONTRIBUTING.md](CONTRIBUTING.md). CI runs the first two on every pull request, and all three on `main`.

## License

[MIT](LICENSE)
