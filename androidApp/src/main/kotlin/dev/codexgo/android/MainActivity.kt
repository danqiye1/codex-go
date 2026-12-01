package dev.codexgo.android

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.codexgo.core.*

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val credentials = CredentialStore(application)
    private val preferences = application.getSharedPreferences("settings", 0)
    val client = MobileClient(DeviceSessionStore(application))
    var state by mutableStateOf(client.currentState); private set
    var endpoint by mutableStateOf(state.endpoint.ifBlank { "wss://" })
    var token by mutableStateOf(credentials.read(state.endpoint))
    var cwd by mutableStateOf(preferences.getString("cwd", "").orEmpty())
    var insecure by mutableStateOf(preferences.getBoolean("insecure", false))
    var storageError by mutableStateOf<String?>(null)
    private val subscription = client.observe { state = it }
    private var hasConnected = false

    fun connect() {
        storageError = null
        runCatching {
            ConnectionConfig(endpoint.trim(), token.trim(), insecure).validate()
            credentials.write(endpoint.trim(), token.trim())
            preferences.edit().putString("cwd", cwd).putBoolean("insecure", insecure).apply()
        }.onFailure { storageError = it.message ?: "Unable to save credentials"; return }
        hasConnected = true
        client.connect(endpoint, token, insecure)
    }
    fun foreground() { if (hasConnected) client.reconnect() }
    fun background() { if (hasConnected) client.disconnect() }
    fun forgetToken() { credentials.clear(); token = ""; client.disconnect(); hasConnected = false }
    override fun onCleared() { subscription.cancel(); client.close() }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: AppViewModel = viewModel()
            val lifecycleOwner = LocalLifecycleOwner.current
            DisposableEffect(vm, lifecycleOwner) {
                val observer = LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_START) vm.foreground()
                    else if (event == Lifecycle.Event.ON_STOP) vm.background()
                }
                lifecycleOwner.lifecycle.addObserver(observer)
                onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
            }
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xFF9AE6B4), background = Color(0xFF101715), surface = Color(0xFF18221E))) {
                App(vm)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(vm: AppViewModel) {
    val s = vm.state
    var settings by remember { mutableStateOf(true) }
    var showThreads by remember { mutableStateOf(false) }
    var draft by remember(s.activeThreadId) { mutableStateOf("") }
    var newThread by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val entries = s.turns.flatMap { turn -> turn.items.map { turn.id to it } }
    LaunchedEffect(entries.size, entries.lastOrNull()?.second?.text?.length) {
        if (entries.isNotEmpty() && (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= entries.size - 3)
            listState.animateScrollToItem(entries.lastIndex)
    }
    Scaffold(
        topBar = {
            TopAppBar(title = { Column { Text("Codex Go"); Text(s.connection.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.labelSmall) } },
                actions = {
                    TextButton(onClick = { showThreads = !showThreads }) { Text("Threads") }
                    TextButton(onClick = { settings = !settings }) { Text("Host") }
                })
        },
        bottomBar = {
            if (s.activeThreadId != null && !settings && !showThreads) Column(Modifier.imePadding().navigationBarsPadding().padding(12.dp)) {
                if (s.activeTurnId != null) OutlinedButton(onClick = vm.client::interrupt, enabled = s.connection == "connected" && !s.busy) { Text("Stop turn") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(draft, { draft = it }, Modifier.weight(1f), placeholder = { Text("Ask Codex…") }, maxLines = 5)
                    Button(onClick = { vm.client.sendPrompt(draft); draft = "" }, enabled = s.canSend && draft.isNotBlank()) { Text("Send") }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            (vm.storageError ?: s.error)?.let { Text(it, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
            s.notice?.let { Text(it, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodySmall) }
            if (s.connection in listOf("connecting", "recovering", "reconnecting") || s.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (s.uncertainPrompt != null) Card(Modifier.fillMaxWidth().padding(12.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text("Check delivery", style = MaterialTheme.typography.titleSmall)
                    Text("This message may have reached the host. Check the recovered history before sending again.")
                    Text(s.uncertainPrompt.orEmpty(), maxLines = 4)
                    if (s.uncertainThreadId != s.activeThreadId) TextButton(onClick = {
                        s.uncertainThreadId?.let(vm.client::openThread); settings = false; showThreads = false
                    }, enabled = s.connection == "connected" && !s.busy) { Text("Open affected conversation") }
                    TextButton(onClick = vm.client::acknowledgeUncertainPrompt,
                        enabled = s.connection == "connected" && s.historyReady && s.activeThreadId == s.uncertainThreadId) { Text("I’ve checked the conversation") }
                }
            }
            when {
                settings -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Connect to your host", style = MaterialTheme.typography.headlineSmall)
                    Text("Your repositories and tools run on this computer. Codex Go keeps you connected.")
                    OutlinedTextField(vm.endpoint, { vm.endpoint = it; vm.token = "" }, label = { Text("Server address") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(vm.token, { vm.token = it }, label = { Text("Bearer token") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    Row { Checkbox(vm.insecure, { vm.insecure = it }); Text("Allow ws:// for development", Modifier.padding(top = 12.dp)) }
                    Text("Insecure access is available in debug builds. Use wss:// for remote connections.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = vm::connect) { Text("Connect") }
                        OutlinedButton(onClick = vm.client::disconnect) { Text("Disconnect") }
                    }
                    TextButton(onClick = vm::forgetToken) { Text("Forget saved token") }
                    if (s.connection == "connected") Button(onClick = { settings = false; showThreads = true }) { Text("Open conversations") }
                }
                showThreads || s.activeThreadId == null -> Column(Modifier.fillMaxSize().padding(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { newThread = true }, enabled = s.connection == "connected" && !s.busy) { Text("New conversation") }
                        TextButton(onClick = vm.client::refreshThreads, enabled = s.connection == "connected") { Text("Refresh") }
                        if (s.connection == "disconnected") TextButton(onClick = vm::connect) { Text("Reconnect") }
                    }
                    if (s.threads.isEmpty()) Text("Your conversations will appear here.", Modifier.padding(vertical = 32.dp))
                    LazyColumn {
                        items(s.threads, key = { it.id }) { thread ->
                            TextButton(onClick = { vm.client.openThread(thread.id); showThreads = false }, enabled = s.connection == "connected" && !s.busy) {
                                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                                    Text(thread.title, style = MaterialTheme.typography.titleMedium)
                                    Text("${thread.cwd} · ${thread.status}", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            HorizontalDivider()
                        }
                        if (s.nextCursor != null) item { TextButton(onClick = vm.client::loadMoreThreads, enabled = s.connection == "connected" && !s.busy) { Text("Load more") } }
                    }
                }
                else -> {
                    if (s.connection == "disconnected") TextButton(onClick = vm::connect) { Text("Reconnect to host") }
                    LazyColumn(state = listState, modifier = Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (entries.isEmpty()) item { Text("Start a conversation with Codex.", style = MaterialTheme.typography.headlineSmall) }
                        items(entries, key = { "${it.first}/${it.second.id}" }) { (_, item) -> ItemCard(item) }
                        items(s.turns.filter { it.status != "inProgress" }, key = { "status/${it.id}" }) { turn ->
                            Text("Turn ${turn.status}", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            // Requests can arrive for a subscribed thread while a different thread is selected.
            s.approvals.firstOrNull()?.let { approval -> ApprovalCard(approval, s.connection == "connected" && !s.busy,
                s.activeThreadId == approval.threadId && s.historyReady, vm.client) }
        }
    }
    if (newThread) AlertDialog(onDismissRequest = { newThread = false }, title = { Text("New conversation") },
        text = { OutlinedTextField(vm.cwd, { vm.cwd = it }, label = { Text("Absolute repository path on host") }) },
        confirmButton = { TextButton(onClick = { vm.client.newThread(vm.cwd); newThread = false; showThreads = false; settings = false }) { Text("Create") } },
        dismissButton = { TextButton(onClick = { newThread = false }) { Text("Cancel") } })
}

@Composable
private fun ItemCard(item: ConversationItem) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.medium).padding(12.dp)) {
        Text(when (item.type) { "userMessage" -> "YOU"; "agentMessage" -> "CODEX"; else -> item.type.uppercase() },
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        SelectionContainer { Text(item.text.ifBlank { "Working…" }, fontFamily = if (item.type == "commandExecution") FontFamily.Monospace else FontFamily.Default) }
        if (item.detail.isNotBlank()) SelectionContainer { Text(item.detail, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
        if (item.status.isNotBlank()) Text(item.status, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun ApprovalCard(approval: PendingApproval, enabled: Boolean, selected: Boolean, client: MobileClient) {
    Card(Modifier.fillMaxWidth().padding(12.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(approval.title, style = MaterialTheme.typography.titleMedium)
            Text(approval.reason)
            if (!selected) TextButton(onClick = { client.openThread(approval.threadId) }, enabled = enabled) { Text("Open conversation to review") }
            Box(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(approval.detail.ifBlank { "Item ${approval.itemId}" }, fontFamily = FontFamily.Monospace) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { client.answerApproval(approval.requestKey, "accept") }, enabled = enabled && selected) { Text("Allow once") }
                OutlinedButton(onClick = { client.answerApproval(approval.requestKey, "decline") }, enabled = enabled && selected) { Text("Deny") }
                TextButton(onClick = { client.answerApproval(approval.requestKey, "cancel") }, enabled = enabled && selected) { Text("Stop") }
            }
        }
    }
}
