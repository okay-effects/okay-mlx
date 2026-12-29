import AppKit
import SwiftUI

/// TEXTS TAUGHT TO THE MODEL (`/admin/ple`): a folder or a file trained into the loaded Qwen4's own PLE rows, beside
/// the requests. Done, it is the model `<repo>+<name>` (opencode gets it with the next sync); the plain model and it
/// run at once. What a preset does, measured: memorize — asked to go on, the text's own lines; manner — its voice.
@MainActor
final class TextsModel: ObservableObject {
    @Published private(set) var state: Admin.Ple?
    @Published private(set) var unread: String?
    @Published var error: String?

    private let admin: Admin

    init(endpoint: String) { admin = Admin(endpoint: endpoint) }

    func refresh() async {
        do { state = try await admin.ple(); unread = nil } catch { unread = error.localizedDescription }
    }

    func teach(name: String, path: URL, preset: String) async {
        var isFolder: ObjCBool = false
        FileManager.default.fileExists(atPath: path.path, isDirectory: &isFolder)
        let body: [String: any Sendable] = ["name": name, isFolder.boolValue ? "folder" : "file": path.path,
                                            "preset": preset]
        do { try await admin.pleTrain(body) } catch { self.error = error.localizedDescription }
        await refresh()
    }

    func stop() async {
        do { try await admin.pleTrain(["stop": true]) } catch { self.error = error.localizedDescription }
        await refresh()
    }

    func forget(_ name: String) async {
        do { try await admin.pleForget(name) } catch { self.error = error.localizedDescription }
        await refresh()
    }
}

struct TextsView: View {
    @StateObject private var model: TextsModel
    @State private var name = ""
    @State private var path: URL?
    @State private var preset = "memorize"
    @State private var forgetting: String?

    init(endpoint: String) { _model = StateObject(wrappedValue: TextsModel(endpoint: endpoint)) }

    private var running: Admin.Ple.Job? { model.state?.job.flatMap { $0.status == "running" ? $0 : nil } }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text("Teach the model a text").font(.headline)
                Text("A folder (its text files) or a file, trained into the loaded Qwen4's own rows. Then ask the model with its name: the plain model stays as it is.")
                    .font(.callout).foregroundStyle(.secondary)
                form
                if let job = model.state?.job { jobView(job) }
                Text("Taught texts").font(.headline)
                let made = model.state?.made ?? []
                if made.isEmpty { Text("None yet.").foregroundStyle(.secondary) }
                ForEach(made, id: \.name) { m in madeView(m) }
                if let why = model.unread {
                    Label(why, systemImage: "exclamationmark.triangle").foregroundStyle(.orange)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .task {
            while !Task.isCancelled {
                await model.refresh()
                try? await Task.sleep(for: .seconds(running == nil ? 4 : 2))
            }
        }
        .alert("Not changed", isPresented: Binding(
            get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button("OK", role: .cancel) { model.error = nil }
        } message: { Text(model.error ?? "") }
        .confirmationDialog("Forget \(forgetting ?? "")?", isPresented: Binding(
            get: { forgetting != nil }, set: { if !$0 { forgetting = nil } })) {
            Button("Forget", role: .destructive) {
                if let n = forgetting { Task { await model.forget(n) } }
                forgetting = nil
            }
        } message: { Text("Its rows are deleted; the model with its name is gone.") }
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Button("Choose a folder or file…") { choose() }
                Text(path?.path ?? String(localized: "nothing chosen"))
                    .lineLimit(1).truncationMode(.middle).foregroundStyle(path == nil ? .secondary : .primary)
            }
            HStack {
                TextField("Name", text: $name).frame(maxWidth: 200)
                Picker("", selection: $preset) {
                    Text("Memorize its lines").tag("memorize")
                    Text("Take its manner").tag("manner")
                }
                .labelsHidden().frame(maxWidth: 220)
                Button("Teach") {
                    if let p = path { Task { await model.teach(name: name, path: p, preset: preset) } }
                }
                .buttonStyle(.borderedProminent)
                .disabled(path == nil || !valid(name) || running != nil)
            }
            if !name.isEmpty && !valid(name) {
                Text("A name: letters, digits, . _ -").font(.caption).foregroundStyle(.orange)
            }
        }
    }

    private func valid(_ n: String) -> Bool {
        n.range(of: "^[A-Za-z0-9][A-Za-z0-9._-]*$", options: .regularExpression) != nil
    }

    private func choose() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = false
        if panel.runModal() == .OK, let url = panel.url {
            path = url
            if name.isEmpty {
                name = url.deletingPathExtension().lastPathComponent
                    .replacingOccurrences(of: "[^A-Za-z0-9._-]", with: "-", options: .regularExpression)
            }
        }
    }

    private func loss(_ x: Double?) -> String { x.map { String(format: "%.2f", $0) } ?? "—" }

    @ViewBuilder private func jobView(_ job: Admin.Ple.Job) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(job.name).bold()
                Text(LocalizedStringKey(job.status)).foregroundStyle(.secondary)
                Spacer()
                if job.status == "running" { Button("Stop and keep") { Task { await model.stop() } } }
            }
            if job.status == "running" {
                ProgressView(value: job.of > 0 ? job.steps / job.of : 0)
                Text("Step \(Int(job.steps)) of \(Int(job.of)); loss now \(loss(job.trainLoss)), unseen part before \(loss(job.heldBefore))")
                    .font(.caption).foregroundStyle(.secondary)
            } else if !job.message.isEmpty {
                Text(job.message).font(.caption).foregroundStyle(.secondary).textSelection(.enabled)
            }
        }
        .padding(10)
        .background(RoundedRectangle(cornerRadius: 8).fill(Color(nsColor: .controlBackgroundColor)))
    }

    private func madeView(_ m: Admin.Ple.Made) -> some View {
        HStack(alignment: .top) {
            VStack(alignment: .leading, spacing: 2) {
                Text(m.name).bold()
                if let r = m.recipe {
                    Text(r.source ?? "").font(.caption).lineLimit(1).truncationMode(.middle)
                    Text("unseen part: \(loss(r.heldBefore)) → \(loss(r.heldAfter)); \(Int(r.epochs ?? 0)) epochs")
                        .font(.caption).foregroundStyle(.secondary)
                    if let from = r.from {
                        Text(from + "+" + m.name).font(.caption.monospaced()).textSelection(.enabled)
                    }
                }
            }
            Spacer()
            Button("Forget…") { forgetting = m.name }.disabled(running?.name == m.name)
        }
        .padding(10)
        .background(RoundedRectangle(cornerRadius: 8).fill(Color(nsColor: .controlBackgroundColor)))
    }
}
