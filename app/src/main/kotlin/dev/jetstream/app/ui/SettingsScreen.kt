package dev.jetstream.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.jetstream.app.voice.Languages
import dev.jetstream.app.settings.AppSettings
import dev.jetstream.app.settings.Engine
import dev.jetstream.app.settings.SpeedProfile
import dev.jetstream.app.voice.VoiceIdentity
import dev.jetstream.core.agent.AgentConfig
import dev.jetstream.core.agent.Effort
import dev.jetstream.core.agent.Provider
import dev.jetstream.core.safety.RiskGate
import dev.jetstream.core.safety.SafetyPolicy
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: AppSettings,
    hasKey: Boolean,
    shortcutCount: Int,
    onChange: ((AppSettings) -> AppSettings) -> Unit,
    onSaveKey: (String?) -> Unit,
    onForgetShortcuts: () -> Unit,
    onBack: () -> Unit,
    onSelfTest: () -> Unit,
    voice: VoiceIdentity,
    speechLanguages: suspend () -> Languages? = { null },
    onDownloadLanguage: (String) -> Unit = {},
) {
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 720.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onBack) { Text("‹ Back") }
                    Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                }

                Card {
                    Title("Direct controls")
                    Hint("Two things JetStream can do instantly, without working through a settings screen, once you allow them here. Without them it still does both, on screen and more slowly. The status below is as of opening this page.")
                    val context = androidx.compose.ui.platform.LocalContext.current
                    val controls = androidx.compose.runtime.remember { dev.jetstream.app.service.DirectControls(context) }
                    listOf(
                        Triple("Do Not Disturb", controls.canSetDoNotDisturb, android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
                        Triple("Brightness (change system settings)", controls.canWriteSettings, android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS),
                    ).forEach { (name, granted, action) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (granted) "$name: allowed" else "$name: not allowed yet", Modifier.weight(1f))
                            if (!granted) TextButton(onClick = {
                                val intent = android.content.Intent(action).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                if (action == android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS) {
                                    intent.data = android.net.Uri.parse("package:" + context.packageName)
                                }
                                runCatching { context.startActivity(intent) }
                            }) { Text("Allow") }
                        }
                    }
                }

                Card {
                    Title("Engine")
                    listOf(
                        Engine.CLAUDE to "AI model, with your own API key",
                        Engine.DEMO to "Scripted demo: fixed steps, no AI model, no key",
                    ).forEach { (engine, label) ->
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = settings.engine == engine,
                                role = Role.RadioButton,
                                onClick = { onChange { it.copy(engine = engine) } },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = settings.engine == engine, onClick = null, modifier = Modifier.padding(10.dp))
                            Text(label)
                        }
                    }
                }

                Card {
                    Title("Provider")
                    Hint("Where your requests, screenshots and on-screen text are sent. Each provider has its own key.")
                    listOf(
                        Provider.ANTHROPIC to "Anthropic, directly (api.anthropic.com)",
                        Provider.OPENROUTER to "OpenRouter (openrouter.ai), which passes them on to a model host and bills you",
                        Provider.OPENAI to "OpenAI, directly (api.openai.com), for its GPT models",
                        Provider.GEMINI to "Gemini, directly (generativelanguage.googleapis.com)",
                        Provider.AZURE to "Azure (self-provided), using your own endpoint and deployment",
                    ).forEach { (provider, label) ->
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = settings.provider == provider,
                                role = Role.RadioButton,
                                onClick = { onChange { it.copy(provider = provider) } },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = settings.provider == provider, onClick = null, modifier = Modifier.padding(10.dp))
                            Text(label)
                        }
                    }
                }

                Card {
                    Title("Model")
                    if (settings.provider == Provider.GEMINI || settings.provider == Provider.AZURE) {
                        val gemini = settings.provider == Provider.GEMINI
                        Hint(if (gemini) "A Gemini model that supports images and function calling." else "Enter your Azure resource endpoint and exact deployment name. Both are required. Your API key is saved separately below.")
                        OutlinedTextField(
                            value = if (gemini) settings.geminiModel else settings.azureDeployment,
                            onValueChange = { typed -> onChange { if (gemini) it.copy(geminiModel = typed.trim()) else it.copy(azureDeployment = typed.trim()) } },
                            label = { Text(if (gemini) "Gemini model ID" else "Azure deployment name") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                        if (!gemini) OutlinedTextField(
                            value = settings.azureEndpoint,
                            onValueChange = { typed -> onChange { it.copy(azureEndpoint = typed.trim()) } },
                            label = { Text("HTTPS Responses endpoint URL") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (settings.provider == Provider.OPENROUTER) {
                        Hint("Any model name from openrouter.ai/models. Claude models are what JetStream is built and tested for.")
                        OutlinedTextField(
                            value = settings.openRouterModel,
                            onValueChange = { typed -> onChange { it.copy(openRouterModel = typed.trim()) } },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text(Provider.OPENROUTER.defaultModel) },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        )
                    } else if (settings.provider == Provider.OPENAI) {
                        Hint("GPT models are an alternative engine. JetStream is built and tested mostly with Claude; see docs/performance.md for how they compare.")
                        AgentConfig.OPENAI_MODELS.forEach { model ->
                            Row(
                                Modifier.fillMaxWidth().selectable(
                                    selected = settings.openAiModel == model,
                                    role = Role.RadioButton,
                                    onClick = { onChange { it.copy(openAiModel = model) } },
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = settings.openAiModel == model, onClick = null, modifier = Modifier.padding(10.dp))
                                Text(model, fontFamily = FontFamily.Monospace)
                            }
                        }
                    } else SpeedProfile.entries.forEach { profile ->
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = settings.speedProfile == profile,
                                role = Role.RadioButton,
                                onClick = { onChange { it.with(profile) } },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = settings.speedProfile == profile, onClick = null, modifier = Modifier.padding(10.dp))
                            Column {
                                Text(profile.label)
                                Text(profile.detail, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (settings.provider == Provider.ANTHROPIC) {
                        Spacer(Modifier.height(8.dp))
                        Title("Or choose by hand")
                    }
                    if (settings.provider == Provider.ANTHROPIC) AgentConfig.MODELS.forEach { model ->
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = settings.model == model,
                                role = Role.RadioButton,
                                onClick = { onChange { it.copy(model = model) } },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = settings.model == model, onClick = null, modifier = Modifier.padding(10.dp))
                            Text(model, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Title("Effort")
                    Hint("Low answers fastest. Raise it if tasks need more careful reasoning.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Effort.entries.forEach { effort ->
                            FilterChip(
                                selected = settings.effort == effort,
                                onClick = { onChange { it.copy(effort = effort) } },
                                label = { Text(effort.name.lowercase().replaceFirstChar(Char::uppercase)) },
                            )
                        }
                    }
                    if (settings.provider != Provider.OPENROUTER) Toggle(
                        "Think before each step",
                        "Slower. Haiku and Sonnet can skip it; Fable and Opus always think.",
                        settings.thinking,
                    ) { on -> onChange { it.copy(thinking = on) } }
                    if (settings.provider == Provider.OPENAI) Toggle(
                        "Priority replies",
                        "Asks OpenAI for its priority tier. Replies come back noticeably sooner; OpenAI charges more per token for it.",
                        settings.priorityTier,
                    ) { on -> onChange { it.copy(priorityTier = on) } }
                    Toggle(
                        "Instant commands",
                        "\"Open Clock\", \"go home\", \"go back\" and switches such as dark theme, Wi-Fi and Bluetooth are done on the device straight away, with no model request.",
                        settings.instantCommands,
                    ) { on -> onChange { it.copy(instantCommands = on) } }
                    Toggle(
                        "Learned shortcuts",
                        "When a request works, JetStream remembers the steps and repeats them the next time you ask for exactly the same thing, with no model request. If the screen is different, the model takes over. The steps, including text you asked it to type, are kept on this device only.",
                        settings.learnedShortcuts,
                    ) { on -> onChange { it.copy(learnedShortcuts = on) } }
                    if (shortcutCount > 0) TextButton(onClick = onForgetShortcuts) {
                        Text(if (shortcutCount == 1) "Forget 1 shortcut" else "Forget $shortcutCount shortcuts")
                    }
                    if (settings.provider == Provider.ANTHROPIC) Toggle(
                        "Fast mode",
                        "Quicker output at a higher price, on ${AgentConfig.FAST_MODE_MODELS.joinToString(" and ")} only.",
                        settings.fastMode,
                    ) { on -> onChange { it.copy(fastMode = on) } }
                }

                Card {
                    Title("Agent")
                    Labelled("Screenshot long edge", "${settings.screenshotLongEdge} px")
                    Slider(
                        value = settings.screenshotLongEdge.toFloat(),
                        onValueChange = { v -> onChange { it.copy(screenshotLongEdge = (v / 28f).roundToInt() * 28) } },
                        valueRange = 644f..2576f,
                    )
                    Hint("Larger screenshots read small text better but cost more and respond slower.")
                    Labelled("Step cap per task", "${settings.stepCap}")
                    Slider(
                        value = settings.stepCap.toFloat(),
                        onValueChange = { v -> onChange { it.copy(stepCap = v.roundToInt()) } },
                        valueRange = 5f..100f,
                    )
                }

                Card {
                    Title("Voice")
                    Toggle("Speak replies", "Say \"On it\", the closing sentence and questions aloud. Off by default: the pill shows the same, and the microphone has to close while JetStream talks.", settings.speakReplies) { on ->
                        onChange { it.copy(speakReplies = on) }
                    }
                    Toggle(
                        "Show text",
                        "Show what was heard, the replies and the checklist on the pill and in the app. Off, you see only " +
                            "that it is listening or working, plus questions, confirmations and errors.",
                        settings.showText,
                    ) { on -> onChange { it.copy(showText = on) } }
                    Toggle(
                        "On-device speech recognition",
                        "Turn off if JetStream shows it is listening but never hears you: speech then goes to the device's default recognizer, which may send audio to its maker.",
                        settings.onDeviceSpeech,
                    ) { on -> onChange { it.copy(onDeviceSpeech = on) } }
                    Toggle(
                        "Speech recognition by OpenAI",
                        "While listening is on, speech the microphone picks up is sent to OpenAI and billed to your key, about half a cent a minute of speech. " +
                            "Silence is not sent: the device decides when someone is speaking. A sentence is kept whole through short pauses. " +
                            "The names of your apps and the short names on screen go with it as words to expect. Needs an OpenAI key saved. " +
                            "Off, or when OpenAI does not answer, this device's recognizer is used.",
                        settings.openAiSpeech,
                    ) { on -> onChange { it.copy(openAiSpeech = on) } }
                    SpeechLanguage(settings.speechLanguage, speechLanguages, onDownloadLanguage) { tag -> onChange { it.copy(speechLanguage = tag) } }
                    Toggle(
                        "Work out misheard words",
                        "A small OpenAI model rewrites what the recognizer wrote when a name or app was plainly misheard. Besides the sentence it is sent the names of your installed apps and the short names on screen and in your recent requests. Needs an OpenAI key. A corrected request that would message or call someone is shown first.",
                        settings.repairSpeech,
                    ) { on -> onChange { it.copy(repairSpeech = on) } }
                    Labelled("Act after a pause of", if (settings.speechSettleMs == 0) "the recognizer decides" else "${settings.speechSettleMs} ms")
                    Slider(
                        value = settings.speechSettleMs.toFloat(),
                        onValueChange = { v -> onChange { it.copy(speechSettleMs = (v / 100f).roundToInt() * 100) } },
                        valueRange = 0f..3000f,
                    )
                    Hint("How long you must be quiet, with no new words, before JetStream acts on what you said. Shorter is quicker but can cut you off when you stop to think. 0 leaves it to the speech recognizer.")
                    Toggle(
                        "Say \"On it\"",
                        "Acknowledge a spoken request at once, while the first step is still being worked out.",
                        settings.acknowledge,
                    ) { on -> onChange { it.copy(acknowledge = on) } }
                    Labelled("Tell side talk from instructions", settings.speechSorting.label)
                    Hint("An open microphone hears everything. This decides what was meant for JetStream, whether it is idle, working or waiting for an answer. Talk with other people is dropped, a correction interrupts, and when it cannot tell, JetStream asks \"Was that for me?\" on the pill. Most sentences are sent to the model that sorts them, with your last requests and replies and the checklist.")
                    dev.jetstream.app.settings.SpeechSorting.entries.forEach { choice ->
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = settings.speechSorting == choice,
                                role = Role.RadioButton,
                                onClick = { onChange { it.copy(speechSorting = choice) } },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = settings.speechSorting == choice, onClick = null, modifier = Modifier.padding(10.dp))
                            Column {
                                Text(choice.label)
                                Hint(choice.hint)
                            }
                        }
                    }
                    Toggle(
                        "Start working while it decides",
                        "When a sentence has to be sorted first, the model is asked what to do about it at the same time, so a real request loses no time. Nothing is done on the screen until the sentence is taken as a request. Side talk then costs the start of one model request.",
                        settings.startWhileJudging,
                    ) { on -> onChange { it.copy(startWhileJudging = on) } }
                    Labelled("Voice engine", settings.voiceEngine.label)
                    dev.jetstream.app.settings.VoiceEngine.entries.forEach { choice ->
                        Row(
                            Modifier.fillMaxWidth().selectable(
                                selected = settings.voiceEngine == choice,
                                role = Role.RadioButton,
                                onClick = { onChange { it.copy(voiceEngine = choice) } },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = settings.voiceEngine == choice, onClick = null, modifier = Modifier.padding(10.dp))
                            Column {
                                Text(choice.label)
                                Hint(choice.hint)
                            }
                        }
                    }
                    Toggle(
                        "Keep listening until I pause",
                        "Tap the mic once and it listens until you tap it again or press STOP: through requests, tasks, questions and silences. You need not say its name, though \"Hey JetStream\" first makes a request certain. While this is on, everything the device hears goes through its speech recognizer, and most of it to the model that tells side talk from instructions.",
                        settings.handsFree,
                    ) { on -> onChange { it.copy(handsFree = on) } }
                    Toggle(
                        "Keep listening while working",
                        "After you tap the mic, the microphone stays on during a task so you can correct it or add " +
                            "something without stopping it. Say stop to end the task, or wait and go on to pause it. " +
                            "Those three words are English only.",
                        settings.keepListening,
                    ) { on -> onChange { it.copy(keepListening = on) } }
                }

                VoiceCard(voice)

                Card {
                    Title("Blocked apps")
                    Hint("JetStream never looks at or acts inside apps whose package name matches one of these patterns. One per line; * matches anything.")
                    OutlinedTextField(
                        value = settings.blockedApps,
                        onValueChange = { v -> onChange { it.copy(blockedApps = v) } },
                        modifier = Modifier.fillMaxWidth().height(180.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                    TextButton(onClick = { onChange { it.copy(blockedApps = SafetyPolicy.DEFAULT_BLOCKED_PATTERNS.joinToString("\n")) } }) {
                        Text("Restore defaults")
                    }
                }

                Card {
                    Title("Approvals")
                    Hint("By default JetStream just does what you ask, deleting and sending included. It stops for a yes only when it is not sure the request was yours or heard right.")
                    Toggle(
                        "Ask before permanent actions",
                        "Before pressing a button whose label matches one of the words below, JetStream stops and shows Allow and Deny on the pill, and the model asks before deleting. Anyone can refuse by voice. Allowing takes a tap, because the microphone also hears \"yes\" said to someone else.",
                        settings.askBeforePermanent,
                    ) { on -> onChange { it.copy(askBeforePermanent = on) } }
                    Toggle(
                        "Also ask before sending and paying",
                        "With the one above on: adds send, post, share, pay, buy, order, subscribe and submit, and tells the model to ask first.",
                        settings.strictApprovals,
                    ) { on -> onChange { it.copy(strictApprovals = on) } }
                    Toggle(
                        "Check when unsure what it heard",
                        "When your words were cut off, joined from two halves, heard over other talk or sound, answered \"Was that for me?\" by voice, or the recognizer was not confident, JetStream stops before deleting, sending, paying or calling and shows what it heard. Typed requests and clearly heard ones go straight through.",
                        settings.checkUnsure,
                    ) { on -> onChange { it.copy(checkUnsure = on) } }
                    Hint("One word or phrase per line, matched as whole words. English only: buttons labelled in other languages, or with an icon and no label, are not caught.")
                    OutlinedTextField(
                        value = settings.riskyTerms,
                        onValueChange = { v -> onChange { it.copy(riskyTerms = v) } },
                        enabled = settings.askBeforePermanent,
                        modifier = Modifier.fillMaxWidth().height(180.dp),
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                    TextButton(onClick = { onChange { it.copy(riskyTerms = RiskGate.DEFAULT_TERMS.joinToString("\n")) } }) {
                        Text("Restore defaults")
                    }
                }

                Card {
                    Title("${settings.provider.label} API key")
                    Hint(if (hasKey) "A key is saved, encrypted with the Android Keystore." else "No key saved.")
                    var key by rememberSaveable { mutableStateOf("") }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = key,
                            onValueChange = { key = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text(if (hasKey) "Replace key" else keyHint(settings.provider)) },
                            visualTransformation = PasswordVisualTransformation(),
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { onSaveKey(key); key = "" }, enabled = key.isNotBlank()) { Text("Save") }
                    }
                    if (hasKey) TextButton(onClick = { onSaveKey(null) }) { Text("Remove key") }
                }

                Card {
                    Title("PC bridge")
                    Toggle(
                        "Let a PC on USB use this device",
                        "For driving this device from an agent on your own computer, such as Claude Code with your own sign-in. It listens only inside the device, reached over the USB cable with adb, never over Wi-Fi. Blocked apps, password fields and confirmations apply as usual, and STOP stops it.",
                        settings.pcBridge,
                    ) { on -> onChange { it.copy(pcBridge = on) } }
                    if (settings.pcBridge && settings.pcBridgeToken.isNotEmpty()) Labelled("Token for the PC", settings.pcBridgeToken)
                }
                Card {
                    Title("Diagnostics")
                    Hint("Runs a fixed script (open Settings, screenshot, swipe, pinch, back, home) through the real agent loop without calling the model. Results go to logcat under the tag JetStream.")
                    FilledTonalButton(onClick = onSelfTest) { Text("Run device self-test") }
                }
            }
        }
    }
}

@Composable
internal fun Title(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
}

@Composable
internal fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(6.dp))
}

/** Lists the kinds of English the on-device recognizer has, since which one fits is for the speaker to say. */
@Composable
private fun SpeechLanguage(chosen: String, load: suspend () -> Languages?, onDownload: (String) -> Unit, onChoose: (String) -> Unit) {
    var languages by androidx.compose.runtime.remember { mutableStateOf<Languages?>(null) }
    var asked by androidx.compose.runtime.remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        languages = load()
        asked = true
    }
    fun english(tags: List<String>) = tags.filter { it.startsWith("en", ignoreCase = true) }
    fun name(tag: String) = java.util.Locale.forLanguageTag(tag).let { "${it.displayName} ($tag)" }
    Labelled("Speech language", if (chosen.isEmpty()) "the device's language" else name(chosen))
    Hint("Pick the English that is closest to how you speak. It applies to on-device recognition, and nothing leaves the device because of it.")
    val installed = english(languages?.installed.orEmpty())
    val downloadable = english(languages?.downloadable.orEmpty())
    if (asked && languages == null) Hint("This device's recognizer does not say which languages it has.")
    (listOf("") + installed + listOfNotNull(chosen.takeIf { it.isNotEmpty() && it !in installed })).distinct().forEach { tag ->
        Row(
            Modifier.fillMaxWidth().selectable(selected = chosen == tag, role = Role.RadioButton, onClick = { onChoose(tag) }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = chosen == tag, onClick = null, modifier = Modifier.padding(10.dp))
            Text(if (tag.isEmpty()) "The device's language" else name(tag))
        }
    }
    downloadable.forEach { tag ->
        TextButton(onClick = { onDownload(tag) }) { Text("Download ${name(tag)}") }
    }
}

@Composable
private fun Labelled(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(label, Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.primary, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Toggle(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

internal fun keyHint(provider: Provider): String = when (provider) {
    Provider.ANTHROPIC -> "sk-ant-…"
    Provider.OPENROUTER -> "sk-or-…"
    Provider.GEMINI -> "Google AI Studio API key"
    Provider.AZURE -> "Azure API key"
    Provider.OPENAI -> "sk-…"
}
