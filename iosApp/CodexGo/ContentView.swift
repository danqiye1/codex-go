import SwiftUI
import Shared

struct ContentView: View {
    @EnvironmentObject private var model: AppModel
    @State private var showHost = true
    @State private var showNewThread = false
    @State private var showConversation = false
    @State private var draft = ""

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                status
                if let message = model.storageError ?? model.state.error {
                    Text(message).font(.callout).foregroundStyle(.red).padding()
                }
                if let notice = model.state.notice {
                    Text(notice).font(.caption).foregroundStyle(.secondary).padding(.horizontal)
                }
                if let uncertain = model.state.uncertainPrompt {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Check delivery").font(.headline)
                        Text("This message may have reached the host. Check the recovered history before sending again.")
                        Text(uncertain).lineLimit(4).foregroundStyle(.secondary)
                        if model.state.activeThreadId != model.state.uncertainThreadId, let thread = model.state.uncertainThreadId {
                            Button("Open affected conversation") {
                                model.client.openThread(id: thread); showHost = false; showConversation = true
                            }.disabled(model.state.connection != "connected" || model.state.busy)
                        }
                        Button("I’ve checked the conversation") { model.client.acknowledgeUncertainPrompt() }
                            .disabled(model.state.connection != "connected" || !model.state.historyReady || model.state.activeThreadId != model.state.uncertainThreadId)
                    }.padding().background(.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 12)).padding()
                }
                if showHost { hostForm }
                else if showConversation && model.state.activeThreadId != nil { conversation }
                else { threads }
                if let approval = model.state.approvals.first { approvalView(approval) }
            }
            .background(Color(red: 0.06, green: 0.09, blue: 0.08))
            .navigationTitle("Codex Go")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button("Threads") { showHost = false; showConversation = false }
                    Button("Host") { showHost.toggle() }
                }
            }
            .sheet(isPresented: $showNewThread) {
                NavigationStack {
                    Form {
                        TextField("Absolute repository path on host", text: $model.cwd)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        Button("Create conversation") {
                            model.client.newThread(cwd: model.cwd)
                            showNewThread = false; showConversation = true; showHost = false
                        }.disabled(model.cwd.isEmpty)
                    }.navigationTitle("New conversation")
                        .toolbar { Button("Cancel") { showNewThread = false } }
                }.presentationDetents([.medium])
            }
            .onChange(of: model.state.activeThreadId) { _ in draft = "" }
        }.tint(Color(red: 0.60, green: 0.90, blue: 0.71))
    }

    private var status: some View {
        HStack {
            Circle().fill(model.state.connection == "connected" ? .green : .orange).frame(width: 7, height: 7)
            Text(model.state.connection.capitalized).font(.caption)
            Spacer()
            if model.state.busy || ["connecting", "recovering", "reconnecting"].contains(model.state.connection) { ProgressView() }
            if model.state.connection == "disconnected" && !showHost { Button("Reconnect") { model.connect() }.font(.caption) }
        }.padding(.horizontal).padding(.vertical, 8)
    }

    private var hostForm: some View {
        Form {
            Section {
                Text("Connect to your host").font(.title2.bold())
                Text("Your repositories and tools run on this computer. Codex Go keeps you connected.").foregroundStyle(.secondary)
            }
            Section("Connection") {
                TextField("wss://your-host", text: $model.endpoint)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                    .onChange(of: model.endpoint) { address in model.token = CredentialStore.read(endpoint: address) }
                SecureField("Bearer token", text: $model.token).textContentType(.password)
                #if DEBUG
                Toggle("Allow ws:// for development", isOn: $model.insecure)
                #endif
                Button("Connect") { model.connect() }
                Button("Disconnect") { model.client.disconnect() }
                Button("Forget saved token", role: .destructive) { model.forgetToken() }
            }
            if model.state.connection == "connected" {
                Button("Open conversations") { showHost = false }
            }
        }.scrollContentBackground(.hidden)
    }

    private var threads: some View {
        List {
            Button("New conversation", systemImage: "plus") { showNewThread = true }
                .disabled(model.state.connection != "connected" || model.state.busy)
            ForEach(model.state.threads, id: \.id) { thread in
                Button {
                    model.client.openThread(id: thread.id)
                    showConversation = true
                } label: {
                    VStack(alignment: .leading, spacing: 5) {
                        Text(thread.title).font(.headline).foregroundStyle(.primary)
                        Text("\(thread.cwd) · \(thread.status)").font(.caption).foregroundStyle(.secondary)
                    }.padding(.vertical, 6)
                }.disabled(model.state.connection != "connected" || model.state.busy)
            }
            if model.state.threads.isEmpty { Text("Your conversations will appear here.").foregroundStyle(.secondary) }
            if model.state.nextCursor != nil {
                Button("Load more") { model.client.loadMoreThreads() }
                    .disabled(model.state.busy || model.state.connection != "connected")
            }
        }.scrollContentBackground(.hidden)
            .refreshable { model.client.refreshThreads() }
    }

    private var conversation: some View {
        VStack(spacing: 0) {
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 16) {
                        if model.state.turns.isEmpty { Text("Start a conversation with Codex.").font(.title2).padding(.vertical) }
                        ForEach(model.state.turns, id: \.id) { turn in
                            ForEach(turn.items, id: \.id) { item in itemView(item) }
                            if turn.status != "inProgress" { Text("Turn \(turn.status)").font(.caption).foregroundStyle(.secondary) }
                        }
                        Color.clear.frame(height: 1).id("bottom")
                    }.padding()
                }
                .defaultScrollAnchor(.bottom)
            }
            VStack(spacing: 8) {
                if model.state.activeTurnId != nil {
                    Button("Stop turn", role: .destructive) { model.client.interrupt() }
                        .disabled(model.state.connection != "connected" || model.state.busy)
                }
                HStack(alignment: .bottom) {
                    TextField("Ask Codex…", text: $draft, axis: .vertical).lineLimit(1...5).textFieldStyle(.roundedBorder)
                    Button("Send") { model.client.sendPrompt(text: draft); draft = "" }
                        .buttonStyle(.borderedProminent).disabled(!model.state.canSend || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }.padding()
        }
    }

    private func itemView(_ item: ConversationItem) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(item.type == "userMessage" ? "YOU" : item.type == "agentMessage" ? "CODEX" : item.type.uppercased())
                .font(.caption.bold()).foregroundStyle(.tint)
            Text(item.text.isEmpty ? "Working…" : item.text)
                .font(item.type == "commandExecution" ? .system(.body, design: .monospaced) : .body).textSelection(.enabled)
            if !item.detail.isEmpty { Text(item.detail).font(.system(.caption, design: .monospaced)).textSelection(.enabled) }
            if !item.status.isEmpty { Text(item.status).font(.caption).foregroundStyle(.secondary) }
        }.frame(maxWidth: .infinity, alignment: .leading).padding()
            .background(.white.opacity(0.04), in: RoundedRectangle(cornerRadius: 12))
    }

    private func approvalView(_ approval: PendingApproval) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(approval.title).font(.headline)
            Text(approval.reason).font(.callout)
            if model.state.activeThreadId != approval.threadId || !model.state.historyReady {
                Button("Open conversation to review") {
                    model.client.openThread(id: approval.threadId); showHost = false; showConversation = true
                }.disabled(model.state.connection != "connected" || model.state.busy)
            }
            ScrollView { Text(approval.detail.isEmpty ? "Item \(approval.itemId)" : approval.detail)
                .font(.system(.caption, design: .monospaced)).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
            }.frame(maxHeight: 160)
            HStack {
                Button("Allow once") { model.client.answerApproval(key: approval.requestKey, decision: "accept") }.buttonStyle(.borderedProminent)
                Button("Deny") { model.client.answerApproval(key: approval.requestKey, decision: "decline") }.buttonStyle(.bordered)
                Button("Stop", role: .destructive) { model.client.answerApproval(key: approval.requestKey, decision: "cancel") }
            }.disabled(model.state.connection != "connected" || model.state.busy || model.state.activeThreadId != approval.threadId || !model.state.historyReady)
        }.padding().frame(maxWidth: .infinity, alignment: .leading).background(.orange.opacity(0.1))
    }
}
