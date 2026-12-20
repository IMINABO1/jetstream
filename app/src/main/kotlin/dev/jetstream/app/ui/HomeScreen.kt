package dev.jetstream.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import dev.jetstream.core.agent.Provider
import dev.jetstream.app.agent.DemoScenario
import dev.jetstream.core.agent.PlanItem
import dev.jetstream.core.agent.PlanStatus
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.jetstream.app.agent.Line
import dev.jetstream.app.agent.Phase
import dev.jetstream.app.agent.RuntimeState
import dev.jetstream.app.agent.Speaker

data class Checklist(
    val serviceOn: Boolean,
    val micGranted: Boolean,
    val hasKey: Boolean,
    val demo: Boolean,
    val provider: Provider = Provider.ANTHROPIC,
) {
    val engineReady: Boolean get() = hasKey || demo
    val ready: Boolean get() = serviceOn && engineReady
}

@Composable
fun HomeScreen(
    state: RuntimeState,
    checklist: Checklist,
    onEnableService: () -> Unit,
    onGrantMic: () -> Unit,
    onSaveKey: (String) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onMic: () -> Unit,
    onNewConversation: () -> Unit,
    onOpenSettings: () -> Unit,
    onDemoMode: (Boolean) -> Unit,
    onProvider: (Provider) -> Unit,
    onRunDemo: (DemoScenario) -> Unit,
    onConfirm: (Boolean) -> Unit,
    onOffer: (Boolean) -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = { CommandBar(state, checklist, onSend, onStop, onMic, onConfirm, onOffer) },
    ) { padding ->
        val listState = rememberLazyListState()
        LaunchedEffect(state.transcript.size, state.transcript.lastOrNull()?.text?.length) {
            if (state.transcript.isNotEmpty()) listState.animateScrollToItem(listState.layoutInfo.totalItemsCount - 1)
        }
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = listState,
                modifier = Modifier.widthIn(max = 720.dp).fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Header(onNewConversation, onOpenSettings) }
                if (!checklist.serviceOn || !checklist.micGranted || !checklist.engineReady) {
                    item { Onboarding(checklist, onEnableService, onGrantMic, onSaveKey, onDemoMode, onProvider) }
                }
                if (checklist.demo) {
                    item { DemoCard(checklist.serviceOn && !state.busy, onRunDemo, onDemoMode) }
                } else if (state.transcript.isEmpty() && checklist.ready) {
                    item { Suggestions(onSend) }
                }
                items(if (state.showText) state.transcript else state.transcript.filter { it.essential }) { Bubble(it) }
                if (state.showText && state.plan.isNotEmpty()) item { PlanCard(state.plan) }
            }
        }
    }
}

@Composable
private fun Header(onNewConversation: () -> Unit, onOpenSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("JetStream", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(
                "Talk to your device and watch it work.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onNewConversation) { Text("New chat") }
        TextButton(onClick = onOpenSettings) { Text("Settings") }
    }
}

@Composable
private fun Onboarding(
    checklist: Checklist,
    onEnableService: () -> Unit,
    onGrantMic: () -> Unit,
    onSaveKey: (String) -> Unit,
    onDemoMode: (Boolean) -> Unit,
    onProvider: (Provider) -> Unit,
) {
    Card {
        Text("Get set up", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))
        Step(
            done = checklist.serviceOn,
            title = "Turn on the JetStream accessibility service",
            detail = "This is what lets JetStream see the screen and touch it. In the list that opens, choose JetStream and switch it on.",
            action = "Open accessibility settings",
            onAction = onEnableService,
        )
        Step(
            done = checklist.micGranted,
            title = "Allow the microphone",
            detail = "Only needed for voice. Typed commands work without it.",
            action = "Allow microphone",
            onAction = onGrantMic,
        )
        var key by rememberSaveable { mutableStateOf("") }
        Step(
            done = checklist.engineReady,
            title = if (checklist.demo) "Scripted demo selected, no API key needed" else "Add your ${checklist.provider.label} API key",
            detail = "Stored encrypted on this device and sent only to ${checklist.provider.host}.",
            action = null,
            onAction = {},
        )
        if (!checklist.engineReady) {
            TextButton(onClick = { onDemoMode(true) }, modifier = Modifier.padding(start = 28.dp)) {
                Text("No key yet? Watch a scripted demo instead")
            }
            FlowRow(Modifier.padding(start = 28.dp)) {
                Provider.entries.forEach { provider ->
                    TextButton(onClick = { onProvider(provider) }, enabled = provider != checklist.provider) {
                        Text(if (provider == checklist.provider) "Using ${provider.label}" else "Use ${provider.label}")
                    }
                }
            }
            Row(Modifier.padding(start = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text(keyHint(checklist.provider)) },
                    visualTransformation = PasswordVisualTransformation(),
                )
                Spacer(Modifier.width(8.dp))
                Button(onClick = { onSaveKey(key); key = "" }, enabled = key.isNotBlank()) { Text("Save") }
            }
        }
    }
}

@Composable
private fun Step(done: Boolean, title: String, detail: String, action: String?, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Box(
            Modifier.size(24.dp).background(
                if (done) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline,
                CircleShape,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (done) "✓" else "", color = MaterialTheme.colorScheme.onSecondary, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (!done) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (action != null) {
                    Spacer(Modifier.height(6.dp))
                    FilledTonalButton(onClick = onAction) { Text(action) }
                }
            }
        }
    }
}

@Composable
private fun PlanCard(plan: List<PlanItem>) {
    Card {
        Text("Plan", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        plan.forEach { item ->
            Text(
                item.toString(),
                style = MaterialTheme.typography.bodyMedium,
                color = if (item.status == PlanStatus.IN_PROGRESS) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DemoCard(canRun: Boolean, onRunDemo: (DemoScenario) -> Unit, onDemoMode: (Boolean) -> Unit) {
    Card {
        Text("Scripted demo", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(
            "No AI model is involved and nothing leaves this device. JetStream follows a fixed script, but reads " +
                "the real screen at every step. The plan demo switches on dark theme, Do Not Disturb and auto-rotate: " +
                "it checks what is already on, tries Quick Settings before Settings search, and is told \"don't change " +
                "that one\" by a simulated voice partway through. It leaves the settings it changed switched on. " +
                "The search demo is a short tour of Settings search. Whatever you type or say in this mode runs the plan demo.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { onRunDemo(DemoScenario.PLAN) }, enabled = canRun) { Text("Run the plan demo") }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = { onRunDemo(DemoScenario.SEARCH) }, enabled = canRun) { Text("Search demo") }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = { onDemoMode(false) }) { Text("Use your model instead") }
        }
    }
}

@Composable
private fun Suggestions(onSend: (String) -> Unit) {
    Card {
        Text("Try saying", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        listOf(
            "Open Settings and turn on dark theme",
            "Set a timer for ten minutes",
            "Open the browser and search for the weather tomorrow",
        ).forEach { suggestion ->
            TextButton(onClick = { onSend(suggestion) }, contentPadding = PaddingValues(0.dp)) { Text("“$suggestion”") }
        }
    }
}

@Composable
private fun Bubble(line: Line) {
    val scheme = MaterialTheme.colorScheme
    val (background, foreground, alignment) = when (line.speaker) {
        Speaker.USER -> Triple(scheme.primaryContainer, scheme.onPrimaryContainer, Alignment.CenterEnd)
        Speaker.ASSISTANT -> Triple(scheme.surfaceContainerHigh, scheme.onSurface, Alignment.CenterStart)
        Speaker.SYSTEM -> Triple(Color.Transparent, scheme.onSurfaceVariant, Alignment.Center)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = alignment) {
        Surface(color = background, contentColor = foreground, shape = RoundedCornerShape(18.dp)) {
            Text(
                line.text,
                modifier = Modifier.widthIn(max = 520.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                style = if (line.speaker == Speaker.SYSTEM) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

@Composable
private fun CommandBar(
    state: RuntimeState,
    checklist: Checklist,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onMic: () -> Unit,
    onConfirm: (Boolean) -> Unit,
    onOffer: (Boolean) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    val send = {
        if (text.isNotBlank()) {
            onSend(text)
            text = ""
        }
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 3.dp) {
        Column(
            Modifier.fillMaxWidth().imePadding().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (state.status.isNotBlank()) {
                Text(
                    state.status,
                    modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(bottom = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.phase == Phase.LISTENING) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
            }
            if (state.confirming != null) {
                Row(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.End) {
                    FilledTonalButton(onClick = { onConfirm(false) }) { Text("Deny") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { onConfirm(true) }) { Text("Allow") }
                }
            }
            if (state.offer != null) {
                Row(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Was that for me?", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(state.offer, style = MaterialTheme.typography.bodyLarge, maxLines = 2)
                    }
                    Spacer(Modifier.width(16.dp))
                    FilledTonalButton(onClick = { onOffer(false) }) { Text("No") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { onOffer(true) }) { Text("Yes") }
                }
            }
            Row(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            when {
                                state.confirming != null -> "Allow or deny above, or type yes or no"
                                state.phase == Phase.ASKING -> "Type your answer"
                                state.busy -> "Redirect it mid-task"
                                checklist.demo -> "Demo mode: anything here runs the demo"
                                else -> "Tell JetStream what to do"
                            }
                        )
                    },
                    maxLines = 3,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    shape = RoundedCornerShape(24.dp),
                )
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(onClick = onMic, enabled = checklist.micGranted) {
                    Text(if (state.phase == Phase.LISTENING || state.hearing) "Listening" else "Mic")
                }
                Spacer(Modifier.width(8.dp))
                if (state.busy) {
                    Button(
                        onClick = onStop,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626), contentColor = Color.White),
                    ) { Text("STOP", fontWeight = FontWeight.Bold) }
                } else {
                    Button(onClick = send, enabled = text.isNotBlank()) { Text("Send") }
                }
            }
        }
    }
}

@Composable
fun Card(content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = scheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().background(
            Brush.linearGradient(listOf(scheme.primary.copy(alpha = 0.35f), scheme.tertiary.copy(alpha = 0.2f))),
            RoundedCornerShape(21.dp),
        ).padding(1.dp),
    ) {
        Column(Modifier.padding(18.dp)) { content() }
    }
}
