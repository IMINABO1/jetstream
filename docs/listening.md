# How JetStream decides what was meant for it

The microphone can stay open for hours. Most of what it hears is not for JetStream: you talk to someone else, you think aloud, a television is on. This page explains how JetStream decides what to act on, what the voice check adds, and which speaker model the check should use.

None of this has been used by a person with a real device. [listening-test.md](listening-test.md) is the script for doing that.

## One decision for every moment

Every sentence goes through `Attention` in `agent-core`. Before, only speech during a task was sorted. A sentence heard while idle started a task whatever it said, and a waiting question took the next sentence as its answer.

`Attention` gives doubt a different outcome in each moment, because a wrong guess costs something different in each.

| Moment | The costly mistake | Clearly for JetStream | In doubt | Clearly not |
| --- | --- | --- | --- | --- |
| Idle | Acting on a private conversation | Starts at once | Shows "Was that for me?" with your words, for 10 seconds | Dropped |
| During a task | Losing a correction | A correction interrupts, the rest is passed on | Passed to the task without interrupting it | Dropped |
| A question is waiting | Sending the task the wrong way | Taken as the answer | Shows "Was that for me?", and the question stays open | Dropped, and the question stays open |
| A delete is waiting | Deleting something | A tap, or "Allow JetStream to do it" in your enrolled voice | Asks for a tap | Dropped. Anything that starts with "no" refuses |

"Stop" comes before all of it. It waits for no model and no voice check, and it works in any voice. It also ends whatever is still being decided, so a request that is at the model when you say "stop" never starts. Stopping for the wrong person costs little. Not stopping can cost a lot.

### What counts as clear without asking a model

Idle speech starts a task with no model call in these cases:

- The sentence starts with "Hey JetStream", as in "Hey JetStream, what's the weather". Recognizers mishear the name, so "jet stream", "jed stream" and similar spellings count. The list of spellings was put together by ear, not collected from a recognizer.
- The name was said alone. JetStream shows "Yes?" and takes the next sentence within 8 seconds.
- You tapped the microphone. The next sentence within 10 seconds is for JetStream.
- The whole sentence is a plain command that JetStream can run on the device, such as "turn on dark mode", or "open" and the name of an installed app.

The name without "hey" is not enough for a longer sentence, because "JetStream opened the wrong app again" is said about it. The model decides that one.

Everything else goes to the small model chosen under **Tell side talk from instructions**. It gets the sentence, your last three requests and replies from the past five minutes, how long ago JetStream last spoke, and the question if one is waiting. That is how "make it fifteen" is understood just after "set a timer for ten minutes". "Yes" goes to the model for 30 seconds after a reply that ended in a question. At other times while idle it is a murmur and is dropped.

During a task, the model gets the task, its plan and the current status line, and nothing more. Its prompt was measured with that, so the figures in [performance.md](performance.md) still describe it.

When the model takes longer than 1.5 seconds, fails or has no key, the answer is "in doubt", and the table above applies. With sorting turned off, the same holds for idle speech and for questions, and every sentence during a task counts as a correction.

With the GPT-Live voice engine, OpenAI's model has already decided that a sentence is a request, so between tasks JetStream acts on it without asking again. During a task it is still sorted, to tell a correction from an addition. It can never allow a delete.

### Why "yes" no longer allows a delete

People say "yes", "okay" and "go ahead" to each other all day, and an open microphone hears it. Those words now make JetStream ask for a tap. Without a voice profile, allowing always takes a tap. Anyone can refuse by voice.

With a voice profile, "Allow JetStream to do it" works when the voice check says the voice is yours. "Allow it" is accepted too but is too short to check. Spoken by three macOS voices it has 0.5 to 0.7 seconds of speech, and the check needs one second. The longer phrase has 1.4 to 1.6 seconds.

## The voice check

### Recording beside the recognizer

Android's `SpeechRecognizer` returns text and keeps the sound to itself. To compare voices, JetStream needs the sound as well.

Android normally gives the microphone to one app at a time. [Its documentation](https://developer.android.com/media/platform/sharing-audio-input) makes an exception for accessibility services, and JetStream is one. The exception is in the Android source for version 11 (`minSdk 30`) and for version 15, in `AudioPolicyService::updateUidStates_l`. So JetStream can open its own `AudioRecord` while the recognizer listens.

This was read in the source and not tried on a device. A manufacturer may have changed it. If it fails, the samples are all zero, the check answers "unknown", and JetStream works as it does without a profile. Part 1 of the [test script](listening-test.md) shows which case a device is in.

The other route is `RecognizerIntent.EXTRA_AUDIO_SOURCE` (Android 13), in which the app records and hands the sound to the recognizer. The documentation does not say that a recognizer has to honour it. No source was found that says the Pixel's does, so JetStream does not depend on it.

### What a result can do

The check answers same, different or unknown.

- **Different** holds a sentence back. A request becomes "Was that for me?", and doubtful talk is dropped. It never blocks "stop", a tap or the keyboard, so a cold or a bad recording cannot lock you out.
- **Same** lets nothing through by itself, because you talk to other people in the same voice. Its one effect is that "Allow JetStream to do it" counts.
- **Unknown** changes nothing.

The comparison runs while the small model is being asked. `Attention` waits at most 400 ms for it.

It is a hint and not a lock. A recording of you can pass, and so can someone who sounds like you. Short commands are the weak spot: less than one second of speech always gives "unknown".

### The profile

You read three sentences aloud. JetStream turns each into a list of numbers that describes the voice, checks that the three agree, and keeps their average.

- The profile is encrypted with a key in the Android Keystore and stays in the app's private storage. Backups and device transfers leave it out.
- Each recording is wiped from memory once it has been turned into numbers. While JetStream listens, the last 15 seconds of sound are held in memory. They are wiped when you turn the microphone off, and are never written to storage.
- The profile and the sound are never sent or logged. The log has loudness figures and the result.
- **Delete my voice** removes the profile and destroys its key.

**None of this is visible yet.** The build has no speaker model, so the setup is hidden and JetStream makes no recording of its own. Adding one means implementing `SpeakerEncoder` and returning it from `SpeakerEncoders.installed()`.

### Which model

A speaker model turns a few seconds of speech into numbers that are close together for one person and far apart for two. Equal error rate (EER) is the usual score: the share of wrong answers when the model is tuned to reject the owner as often as it accepts a stranger. Lower is better.

| Model | Licence | File | EER on VoxCeleb1-O | Notes |
| --- | --- | --- | --- | --- |
| **3D-Speaker CAM++, English** | Apache 2.0 | 29.6 MB | 0.73% | 7.2 million parameters. Processes speech in 0.013 of its length on one CPU thread, by its authors' figures |
| 3D-Speaker ERes2NetV2 | Apache 2.0 | 71.4 MB | 0.61% | Most accurate here, at more than twice the size |
| WeSpeaker CAM++ LM | Conflicting: Apache 2.0 on the model card, CC BY 4.0 in its documentation | 29.3 MB | 0.66 to 0.71% | Same design as the first |
| WeSpeaker ResNet34 LM | As above | 26.5 MB | 0.72 to 0.80% | About four times the arithmetic of CAM++ |
| NVIDIA TitaNet large | CC BY 4.0 | 101.4 MB | Not compared | Large for a phone app |

The figures are the authors' own, on interviews with celebrities. Short commands said across a room are harder, and nobody has measured these models on that.

**Recommendation: 3D-Speaker CAM++**, run with [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) (Apache 2.0). It is as small as the alternatives, needs the least arithmetic, and its licence is clear. The sherpa-onnx library also computes the sound features the model expects, so JetStream does not need its own code for that. The library file with everything linked in is 42.1 MB for all processor types. Keeping only `arm64-v8a` would add less. How much less was not measured.

The thresholds between same, different and unknown must be set from recordings on the tablet. Taking them from the model's papers would be a guess.

## Noise

| Where the sound goes | What JetStream does |
| --- | --- |
| Android's recognizer | Nothing. The recognizer owns that recording, and cleaning it up is its job |
| JetStream's own recording | Uses the `VOICE_RECOGNITION` source, with no noise suppression, because suppression changes how a voice sounds. Speech less than 10 dB above the room gives "unknown" |
| GPT-Live | Uses `VOICE_COMMUNICATION` with Android's echo canceller and noise suppressor. This was already so |

Each listening session logs its loudest and its quietest level. A small gap between them means a noisy room or a distant speaker.

A television is speech and not noise, so a loudness figure cannot catch it. The small model and the voice check have to.

**No improvement in noise has been measured.** The 10 dB limit and the other loudness limits are guesses until someone records in a real room.
