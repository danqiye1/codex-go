import SwiftUI
import Shared

@MainActor
final class AppModel: ObservableObject {
    let client = MobileClient(store: DeviceSessionStore())
    @Published var state: ClientState
    @Published var endpoint: String
    @Published var token: String
    @Published var cwd = UserDefaults.standard.string(forKey: "host.cwd") ?? ""
    @Published var insecure = UserDefaults.standard.bool(forKey: "host.insecure")
    @Published var storageError: String?
    private var subscription: StateSubscription?
    private var hasConnected = false

    init() {
        let snapshot = client.currentState
        state = snapshot
        endpoint = snapshot.endpoint.isEmpty ? "wss://" : snapshot.endpoint
        token = CredentialStore.read(endpoint: snapshot.endpoint)
        subscription = client.observe { [weak self] state in self?.state = state }
    }

    func connect() {
        storageError = nil
        #if !DEBUG
        insecure = false
        #endif
        let address = endpoint.trimmingCharacters(in: .whitespacesAndNewlines)
        let credential = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: address), ["ws", "wss"].contains(url.scheme ?? ""),
              url.host != nil, !credential.isEmpty, url.user == nil, url.password == nil,
              url.query == nil, url.fragment == nil, url.scheme == "wss" || insecure else {
            storageError = "Enter a valid wss:// address and bearer token. Enable development access to use ws://."
            return
        }
        do { try CredentialStore.write(endpoint: address, token: credential) }
        catch { storageError = error.localizedDescription; return }
        UserDefaults.standard.set(cwd, forKey: "host.cwd")
        UserDefaults.standard.set(insecure, forKey: "host.insecure")
        hasConnected = true
        client.connect(endpoint: address, token: credential, allowInsecure: insecure)
    }

    func foreground() { if hasConnected { client.reconnect() } }
    func background() { if hasConnected { client.disconnect() } }
    func forgetToken() {
        CredentialStore.remove(endpoint: state.endpoint)
        token = ""
        hasConnected = false
        client.disconnect()
    }
}

@main
struct CodexGoApp: App {
    @StateObject private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase
    var body: some Scene {
        WindowGroup {
            ContentView().environmentObject(model).preferredColorScheme(.dark)
                .onChange(of: scenePhase) { phase in
                    if phase == .active { model.foreground() }
                    else if phase == .background { model.background() }
                }
        }
    }
}
