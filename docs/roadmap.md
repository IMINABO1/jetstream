# Roadmap

What exists today is the Android app in this repository. Everything under "Other platforms" below is a plan: **none of it has been started, and there is no code for it here.**

## Android: next

1. **Run the live loop on more devices** (Galaxy S24 next; a Pixel Tablet has had a first outing), and on longer tasks than the short settings changes Claude has completed, and tune the prompt, the settle delay and the screenshot size from what goes wrong. Nothing else on this list matters until this is done.
2. **Exercise more of the request surface against the live API.** The first live runs found one rejected request shape (now fixed) that the local replay could not catch. Thinking at higher effort, fast mode, refusal fallbacks and long histories have still only met the replay.
3. **Voice on real hardware.** Speech in and out have only been shown to start on an emulator without audio. Keeping the microphone open during a task is tested from the recogniser's callbacks inward; whether recognisers stay usable for a whole task, and how much room noise ends up in front of Claude, is unknown. [listening-test.md](listening-test.md) is the script for a first session with real people, a television and noise.
4. **Plans and interruptions with Claude.** One spoken redirection has worked with Claude; the checklist for several goals and most kinds of mid-task remark have only been driven by a script. Tune the prompt once real runs show what Claude does with them.
5. **A real signing key** and a first tagged release. See [releasing.md](releasing.md).
6. **Better hands-free:** a speaker model for the voice check, which is built and waits for one ([listening.md](listening.md#which-model)). A wake word that runs on the device, so that side talk no longer has to go to a cloud model to be told apart. Barge-in while JetStream is speaking.
7. **Less pill flicker.** The pill hides for each screenshot so the model never sees its own controls. Removing the flicker needs a capture path that excludes one window, which the accessibility screenshot API does not offer.
8. **Confirmation gate and the stop, wait and go on words in more languages**, and for buttons that have an icon but no label.
9. **Fast-mode rate limits:** fall back to standard speed on a 429 instead of failing the task.

### Would a shell route (Shizuku, adb) add much?

Not built, and JetStream does not use adb, root or Shizuku. For what people ask for most, the ordinary app permissions already cover it: Do Not Disturb, brightness, volume, flashlight, media keys, the clipboard and hand-offs to other apps are direct commands today. A shell would add the switches Android reserves for the system: Wi-Fi, Bluetooth, mobile data, airplane mode, location, battery saver, dark theme and granting permissions. Those currently take one model request plus a settings page (2 to 6 s) instead of milliseconds. The price is a setup most users will not do (developer options, wireless debugging, a second app) and a much larger blast radius if the model is wrong. Worth offering only as an opt-in for people who already run Shizuku; not a default.

### Where voice stands (16 December 2026)

Merged: speech recognition by OpenAI as a setting (off by default), sentences kept whole through pauses, halting and silencing by meaning during a task, "Listening is off" on the pill, logging of microphone presses and switch changes.

Not proven: any of it with a person's voice. OpenAI speech has run on an emulator with recordings in place of the microphone only; the voice detection has seen clean recordings and no noisy room; halting by meaning is measured on 160 hand-written phrases, not held out.

Next, in order:

1. A read-aloud screen that scores the device's recognizer and OpenAI on the same sentences in the user's own voice, with recordings kept on the device and deleted after scoring.
2. Sorting with context: recent phrases, task state and a waiting question given to the sorter, measured first on `scripts/sessions/`.
3. Quiet in other wordings while idle or while a question waits; today only the mid-task sorter knows it.
4. The notification shade and quick settings as direct commands.
5. Head starts on partial speech, "undo that" after an instant command, and no learned shortcut for anything that sends.

## Other platforms (not started)

`agent-core` was kept free of Android so that these could reuse it. Each platform needs a new `DeviceController`: a way to take a screenshot, list on-screen elements, inject touches or pointer events, and type.

### iOS

iOS has no equivalent of an Android accessibility service that can drive other apps, so an iOS agent cannot live entirely on the phone. Two routes are worth trying:

- **WebDriverAgent over USB.** A Mac or PC next to the device runs the agent loop and drives the iPhone or iPad through WebDriverAgent, the XCUITest-based server Appium uses. It can take screenshots, read the accessibility tree, tap, swipe and type. It needs a developer-signed WebDriverAgent build on the device and a cable or network link to the computer.
- **AirPlay plus HID.** Mirror the screen to a computer over AirPlay for the picture, and send touches back as a pointer device (AssistiveTouch with a Bluetooth or USB HID mouse and keyboard). No developer signing on the device, but there is no element list, so the model works from pixels alone, and multi-touch is limited to what a pointer can do.

Open questions: latency over each route, whether pinch and multi-finger gestures can be done at all on the HID route, and how STOP and the touch ripples should work when the agent is not on the device.

### Desktop (Windows, macOS, Linux)

The same loop with screenshots from the OS, the platform accessibility API for the element list (UI Automation, AX, AT-SPI), and synthesized mouse and keyboard input. Blocked apps and the confirmation gate carry over. The hard parts are multiple windows and monitors, and making sure a person can always interrupt.

### Browser extension

A narrower agent that acts inside one tab: the DOM replaces the element list, clicks and typing go through the page, and a screenshot is one tab capture. It is the cheapest of the three to build and the easiest to sandbox, but it only works in the browser.

## Not planned

- A JetStream server or account. Requests go from your device to Anthropic with your own key.
- Acting inside banking, wallet, payment, password manager or authenticator apps.
- Solving CAPTCHAs or bypassing lock screens and permission prompts.
