import AppKit
import Combine
import SwiftUI

@main
struct OkayMLX: App {
    @StateObject private var hub = Hub()

    var body: some Scene {
        Window("okay-mlx", id: "control-panel") {
            ControlPanel(hub: hub, model: hub.panel, installer: hub.installer, library: hub.library)
        }
        .defaultSize(width: 760, height: 620)
        .windowResizability(.contentMinSize)
        // the menu bar item (spec §3.2): the state, the model in memory, a switch — the app stays while it is there
        MenuBarExtra {
            MenuView(model: hub.panel, library: hub.library)
        } label: {
            Image(systemName: hub.symbol)
        }
        .menuBarExtraStyle(.window)
    }
}

/// What the window and the menu share: the service, the downloads, the models — read every few seconds.
@MainActor
final class Hub: ObservableObject {
    let panel = PanelModel()
    let installer = InstallModel()
    let library = LibraryModel()
    // the gateway's and its model's use of the Mac, sampled while the app runs (the Resources tab charts it)
    let history = UsageHistory()
    private var forwarding: [AnyCancellable] = []

    init() {
        // the menu bar's symbol follows the service: the hub changes when they do
        forwarding = [panel.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() },
                      library.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }]
        library.refreshAfterAction = { [weak self] in await self?.refresh(rescan: true) }
        Task { [weak self] in
            while !Task.isCancelled {
                await self?.refresh()
                // every second while a generation runs (its tokens are watched), else every 4
                let busy = (self?.library.admin?.running ?? 0) > 0
                try? await Task.sleep(for: .seconds(busy ? 1 : 4))
            }
        }
    }

    func refresh(rescan: Bool = false) async {
        await panel.refresh()
        if let status = panel.status { await library.refresh(status, rescan: rescan) }
        history.take(pid: panel.status?.pid, admin: library.admin)
    }

    /// The menu bar's symbol: generating, a model in memory, none, the service down.
    var symbol: String {
        guard panel.status?.apiReady == true else { return "cpu" }
        if (library.admin?.running ?? 0) > 0 { return "cpu.fill" }
        return library.admin?.loaded == nil ? "memorychip" : "memorychip.fill"
    }
}

@MainActor
final class PanelModel: ObservableObject {
    @Published private(set) var status: Service.Status?
    @Published private(set) var busy = false
    @Published private(set) var refreshError: String?
    @Published var actionError: String?

    private let service = Service()
    private var revision = 0
    private var refreshing = false

    func refresh() async {
        guard !busy, !refreshing else { return }
        refreshing = true
        defer { refreshing = false }
        await read(revision)
    }

    private func read(_ expected: Int) async {
        do {
            let latest = try await service.status()
            guard expected == revision else { return }
            status = latest
            refreshError = nil
        } catch {
            guard expected == revision else { return }
            refreshError = error.localizedDescription
        }
    }

    func perform(_ action: Service.Action) async {
        guard !busy else { return }
        revision += 1
        busy = true
        defer { busy = false }
        do {
            try await service.perform(action)
        } catch {
            actionError = error.localizedDescription
        }
        await read(revision)
    }
}

struct ControlPanel: View {
    private enum Tab: String, CaseIterable {
        case overview = "Overview"
        case models = "Models"
        case clients = "Clients"
        case abilities = "Abilities"
        case learning = "Learning"
        case texts = "Texts"
        case resources = "Resources"
        case log = "Log"
    }

    let hub: Hub
    @ObservedObject var model: PanelModel
    @ObservedObject var installer: InstallModel
    @ObservedObject var library: LibraryModel
    // OKAY_MLX_PANEL_TAB opens a tab (Overview, Models, Clients, Abilities, Learning, Texts, Resources, Log): for screenshots and scripts
    @State private var tab = ProcessInfo.processInfo.environment["OKAY_MLX_PANEL_TAB"].flatMap(Tab.init) ?? .overview
    @State private var confirmStop = false
    @State private var copied = false

    var body: some View {
        VStack(alignment: .leading, spacing: 20) {
            header
            Picker("Section", selection: $tab) {
                ForEach(Tab.allCases, id: \.self) { Text(LocalizedStringKey($0.rawValue)).tag($0) }
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            if let error = model.refreshError {
                Label(error, systemImage: "exclamationmark.triangle")
                    .font(.callout)
                    .foregroundStyle(.orange)
            }
            InstallProgressView(installer: installer)
            if let status = model.status {
                switch tab {
                case .overview: overview(status)
                case .models: ModelsView(status: status, busy: model.busy, installer: installer, library: library) {
                    await refreshAll()
                }
                case .clients: ClientsView(status: status, library: library)
                case .abilities: CalculatorsView(endpoint: status.endpoint)
                case .learning: LearningView(endpoint: status.endpoint)
                case .texts: TextsView(endpoint: status.endpoint)
                case .resources: ResourcesView(pid: status.pid, history: hub.history)
                case .log: log(status)
                }
            } else if model.refreshError == nil {
                Spacer()
                ProgressView("Checking service…")
                    .frame(maxWidth: .infinity)
                Spacer()
            } else {
                Spacer()
            }
        }
        .padding(24)
        .frame(minWidth: 580, minHeight: 510)
        .background(Color(nsColor: .windowBackgroundColor))
        // the hub reads every few seconds; the window, when it opens, at once
        .task { await hub.refresh(rescan: true) }
        .alert("Model action failed", isPresented: Binding(
            get: { library.error != nil }, set: { if !$0 { library.error = nil } }
        )) {
            Button("OK", role: .cancel) { library.error = nil }
        } message: {
            Text(library.error ?? "")
        }
        .alert("Command failed", isPresented: Binding(
            get: { model.actionError != nil }, set: { if !$0 { model.actionError = nil } }
        )) {
            Button("OK", role: .cancel) { model.actionError = nil }
        } message: {
            Text(model.actionError ?? "")
        }
        .alert("Installation failed", isPresented: Binding(
            get: { installer.error != nil }, set: { if !$0 { installer.error = nil } }
        )) {
            Button("OK", role: .cancel) { installer.error = nil }
        } message: {
            Text(installer.error ?? "")
        }
        .confirmationDialog("Disable automatic startup?", isPresented: $confirmStop) {
            Button("Disable and Stop", role: .destructive) { run(.disableAutostart) }
        } message: {
            Text("The service will stop. Current requests will be interrupted.")
        }
    }

    private var header: some View {
        HStack(spacing: 13) {
            Image(systemName: "cpu")
                .font(.system(size: 24, weight: .medium))
                .foregroundStyle(.white)
                .frame(width: 48, height: 48)
                .background(
                    LinearGradient(colors: [.indigo, .blue], startPoint: .topLeading, endPoint: .bottomTrailing),
                    in: RoundedRectangle(cornerRadius: 13)
                )
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text("okay-mlx").font(.system(size: 26, weight: .semibold))
                Text("Local model server").font(.callout).foregroundStyle(.secondary)
            }
            Spacer()
            if model.busy {
                ProgressView().controlSize(.small).accessibilityLabel("Running command")
            }
            Button {
                Task { await refreshAll() }
            } label: {
                Label("Refresh", systemImage: "arrow.clockwise")
            }
            .disabled(model.busy)
        }
    }

    private func overview(_ status: Service.Status) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                VStack(alignment: .leading, spacing: 13) {
                    HStack {
                        Label(stateText(status), systemImage: "circle.fill")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(stateColor(status))
                        Spacer()
                        if let pid = status.pid {
                            Text("PID \(pid)").font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                        }
                    }
                    loadedModel(status)
                    Divider()
                    HStack {
                        Text(status.endpoint).font(.callout.monospaced()).textSelection(.enabled)
                        Spacer()
                        Button {
                            NSPasteboard.general.clearContents()
                            copied = NSPasteboard.general.setString(status.endpoint, forType: .string)
                        } label: {
                            let title: LocalizedStringKey = copied ? "Copied" : "Copy URL"
                            Label(title, systemImage: copied ? "checkmark" : "doc.on.doc")
                        }
                        .onChange(of: status.endpoint) { copied = false }
                    }
                }
                .padding(16)
                .background(cardBackground, in: RoundedRectangle(cornerRadius: 12))

                VStack(alignment: .leading, spacing: 13) {
                    Text("Service controls").font(.headline)
                    HStack {
                        let needsEnabling = status.enabled == false || !status.installed
                        let startTitle: LocalizedStringKey = needsEnabling ? "Enable and Start" : "Start"
                        Button(startTitle) {
                            if status.cachedModels.contains(status.startupModel) || status.loaded {
                                run(.start)
                            } else {
                                installer.server(status) { await model.refresh() }
                            }
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(status.pid != nil || (!status.installed && !status.binaryExists))
                        Button("Stop") { run(.stop) }
                            .disabled(!status.loaded)
                        Button("Restart") { run(.restart) }
                            .disabled(!status.loaded)
                    }
                    .disabled(model.busy || installer.running || model.refreshError != nil)
                    Divider()
                    Toggle(isOn: Binding(get: { status.autostart }, set: { enabled in
                        if enabled {
                            run(.enableAutostart)
                        } else if status.loaded {
                            confirmStop = true
                        } else {
                            run(.disableAutostart)
                        }
                    })) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("Start at macOS login").font(.subheadline.weight(.medium))
                            Text("Startup model: \(status.startupModel)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .textSelection(.enabled)
                        }
                    }
                    .toggleStyle(.switch)
                    .accessibilityLabel("Start at macOS login")
                    .disabled(model.busy || installer.running || model.refreshError != nil || status.enabled == nil ||
                              (!status.installed && !status.binaryExists))
                    if !status.binaryExists || !status.installed ||
                        (!status.loaded && !status.cachedModels.contains(status.startupModel)) {
                        let title: LocalizedStringKey = status.binaryExists ? "Set up service" : "Install server"
                        Button(title) {
                            installer.server(status) { await model.refresh() }
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(model.busy || installer.running)
                        Text("Downloads the server from GitHub Releases and its startup model from Hugging Face.")
                            .font(.caption).foregroundStyle(.secondary)
                    } else if status.autostart && !status.loaded {
                        Text("The service will start at the next macOS login.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .padding(16)
                .background(cardBackground, in: RoundedRectangle(cornerRadius: 12))
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private var cardBackground: Color { Color(nsColor: .controlBackgroundColor) }

    private func refreshAll() async { await hub.refresh(rescan: true) }

    /// The model in memory now (the server's /admin/status): its memory, how it runs, the last answer's speed —
    /// unloaded and loaded from here, and unloaded by itself when idle.
    @ViewBuilder
    private func loadedModel(_ status: Service.Status) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Model in memory").font(.caption).foregroundStyle(.secondary)
            if let admin = library.admin {
                if let loading = admin.loading {
                    HStack {
                        ProgressView().controlSize(.small)
                        Text("Loading \(loading)…").font(.callout.monospaced())
                    }
                } else if let loaded = admin.loaded {
                    Text(Library.title(loaded.model) + (loaded.adapter.map { " + \($0)" } ?? ""))
                        .font(.system(size: 19, weight: .semibold))
                    Text(loaded.model).font(.caption.monospaced()).foregroundStyle(.secondary).textSelection(.enabled)
                    HStack(spacing: 14) {
                        stat("Memory", admin.mlx_active_bytes >= 0
                             ? admin.mlx_active_bytes.formatted(.byteCount(style: .memory)) : "—")
                        if loaded.mixture {
                            stat("Experts", loaded.expert_slots == 0 ? String(localized: "all in memory")
                                 : String(localized: "\(loaded.expert_slots) hot a layer"))
                        }
                        stat("Generating", admin.running == 0 ? String(localized: "idle") : "\(admin.running)")
                        if let last = admin.last_generation {
                            stat("Last answer", last.tokens < 8
                                 ? String(format: "%d tokens in %.1f s · %d in (%d cached)", last.tokens,
                                          Double(last.decode_ms ?? 0) / 1000, last.prompt_tokens, last.cached_tokens)
                                 : String(format: "%.0f tok/s · %d in (%d cached)",
                                          last.decode_per_second, last.prompt_tokens, last.cached_tokens))
                        }
                    }
                    if let cache = admin.prefix_cache {
                        Text(String(localized: "Prefix cache: \(cache.memory_entries) in memory (\(cache.memory_bytes.formatted(.byteCount(style: .memory)))), \(cache.disk_entries) on disk (\(cache.disk_bytes.formatted(.byteCount(style: .file))))"))
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    if let waiting = admin.waiting, waiting > 0 {
                        Text(String(localized: "\(waiting) request(s) waiting for room")).font(.caption).foregroundStyle(.orange)
                    }
                    ForEach(Array((admin.generations ?? []).enumerated()), id: \.offset) { _, going in
                        HStack(spacing: 8) {
                            if let share = going.prefill {
                                ProgressView(value: share).frame(width: 90)
                            } else {
                                ProgressView().controlSize(.mini)
                            }
                            Text(going.client).font(.callout.weight(.medium))
                            Text(going.prompt_tokens < 0 ? String(localized: "reading the prompt… \(Int((going.prefill ?? 0) * 100))%")
                                 : String(localized: "\(going.tokens) tokens · \(Int(going.per_second)) tok/s · prompt \(going.prompt_tokens) (\(going.cached_tokens) cached)"))
                                .font(.callout.monospacedDigit()).foregroundStyle(.secondary)
                        }
                    }
                } else {
                    Text("No model in memory").font(.system(size: 19, weight: .semibold))
                    Text("The next request loads the one it names, else \(admin.last_model).")
                        .font(.caption).foregroundStyle(.secondary)
                }
                HStack {
                    if admin.loaded != nil {
                        Button("Unload") { library.unload() }
                            .help("Give the memory back; the next request loads a model again.")
                    } else {
                        Button("Load \(Library.title(admin.last_model))") { library.load(admin.last_model) }
                    }
                    if admin.loaded != nil {
                        Button("Cancel all") { library.cancelAll() }
                            .disabled(admin.running == 0 && (admin.waiting ?? 0) == 0)
                            .help("Stop every generation and drop the requests waiting for room.")
                        if admin.loaded?.mixture == true {
                            Menu("Experts") {
                                ForEach([0, 16, 32, 64, 96], id: \.self) { n in
                                    Button(n == 0 ? String(localized: "All in memory") : String(localized: "\(n) hot a layer")) {
                                        library.setSlots(n)
                                    }
                                }
                            }
                            .fixedSize()
                            .help("Set the hot experts a layer by hand; the memory fitting may move them again.")
                        }
                        Menu("Cache") {
                            Button("Write to disk now") { library.prefixes("persist") }
                            Button("Clear the memory copies") { library.prefixes("clear") }
                        }
                        .fixedSize()
                    }
                    Spacer()
                    Picker("Unload when idle", selection: Binding(
                        get: { library.unloadAfter }, set: { library.setUnloadAfter($0) }
                    )) {
                        Text("Never").tag(0)
                        Text("after 10 min").tag(10)
                        Text("after 30 min").tag(30)
                        Text("after 1 hour").tag(60)
                        Text("after 3 hours").tag(180)
                    }
                    .fixedSize()
                }
                .disabled(library.working != nil || admin.loading != nil)
            } else if let error = library.adminError {
                Text(error).font(.callout).foregroundStyle(.orange)
            } else {
                Text(status.pid == nil ? "—" : String(localized: "Waiting for the server…"))
                    .font(.system(size: 19, weight: .semibold))
            }
        }
    }

    private func stat(_ title: LocalizedStringKey, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).font(.caption2).foregroundStyle(.secondary)
            Text(value).font(.callout.monospacedDigit())
        }
    }

    private func log(_ status: Service.Status) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                VStack(alignment: .leading, spacing: 3) {
                    Text("Service log").font(.headline)
                    Text("Last 64 KiB").font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                if let url = status.log {
                    Button("Show in Finder") { NSWorkspace.shared.activateFileViewerSelecting([url]) }
                        .disabled(!FileManager.default.fileExists(atPath: url.path))
                }
            }
            LogText(text: status.logText.isEmpty ? String(localized: "The log is empty.") : status.logText)
                .background(cardBackground, in: RoundedRectangle(cornerRadius: 10))
        }
    }

    private func stateText(_ status: Service.Status) -> LocalizedStringKey {
        if status.apiReady { return "API available" }
        if status.pid != nil { return "Process running · API unavailable" }
        if status.loaded { return "Waiting for process" }
        return status.installed ? "Service stopped" : "Service not configured"
    }

    private func stateColor(_ status: Service.Status) -> Color {
        if status.apiReady { return .green }
        if status.loaded { return .orange }
        return .secondary
    }

    private func run(_ action: Service.Action) {
        Task { await model.perform(action) }
    }
}

private struct LogText: NSViewRepresentable {
    let text: String

    func makeNSView(context: Context) -> NSScrollView {
        let scroll = NSTextView.scrollableTextView()
        let view = scroll.documentView as! NSTextView
        view.isEditable = false
        view.drawsBackground = false
        view.font = .monospacedSystemFont(ofSize: 12, weight: .regular)
        view.textContainerInset = NSSize(width: 12, height: 12)
        scroll.drawsBackground = false
        return scroll
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        guard let view = scroll.documentView as? NSTextView, view.string != text else { return }
        let nearBottom = view.bounds.maxY - scroll.contentView.bounds.maxY < 32
        let visible = scroll.contentView.bounds.origin
        view.string = text
        if nearBottom {
            view.scrollToEndOfDocument(nil)
        } else {
            scroll.contentView.scroll(to: visible)
        }
    }
}
