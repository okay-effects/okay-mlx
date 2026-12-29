import SwiftUI

/// THE LEARNING IN A PERSON'S HANDS (specs/learning-panel.md): what went wrong found, lessons written of it by the
/// model, measured, withdrawn — now or by night; the lessons agents are told, and a rule of one's own. The gateway
/// runs it and keeps what it said: okay-remote on the phone shows the same.
@MainActor
final class LearningModel: ObservableObject {
    @Published private(set) var learning: Admin.Learning?
    @Published private(set) var lessons: [Admin.Lesson] = []
    @Published private(set) var unread: String?
    @Published var error: String?

    private let admin: Admin

    init(endpoint: String) { admin = Admin(endpoint: endpoint) }

    func refresh() async {
        do { (learning, lessons) = (try await admin.learning(), try await admin.lessons()); unread = nil }
        catch { unread = error.localizedDescription }
    }

    func ask(_ body: [String: any Sendable]) async {
        do { try await admin.learn(body) } catch { self.error = error.localizedDescription }
        await refresh()
    }

    func retire(_ lesson: Admin.Lesson) async {
        do { try await admin.retire(lesson.id) } catch { self.error = error.localizedDescription }
        await refresh()
    }
}

struct LearningView: View {
    @StateObject private var model: LearningModel
    @State private var shown: String?
    @State private var rule = ""

    init(endpoint: String) { _model = StateObject(wrappedValue: LearningModel(endpoint: endpoint)) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                if let learning = model.learning {
                    runs(learning)
                    teach
                    let told = model.lessons.filter(\.told), others = model.lessons.filter { $0.live && !$0.told }
                    if !others.isEmpty {
                        Text("Not told: \(others.count)").font(.headline)
                        ForEach(others) { l in
                            card(l) {
                                Button("Tell every agent") {
                                    Task { await model.ask(["action": "tell", "id": l.id, "rule": l.rule]) }
                                }
                                .buttonStyle(.borderedProminent)
                                Button("Drop it") { Task { await model.retire(l) } }
                            }
                        }
                    }
                    Text("Told to agents: \(told.count)").font(.headline)
                    if told.isEmpty { Text("None yet.").foregroundStyle(.secondary) }
                    ForEach(told) { l in card(l) { Button("Stop telling it") { Task { await model.retire(l) } } } }
                } else if model.unread == nil { ProgressView() }
                if let why = model.unread {
                    Label(why, systemImage: "exclamationmark.triangle").foregroundStyle(.orange)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .task {
            while !Task.isCancelled {
                await model.refresh()
                try? await Task.sleep(for: .seconds(model.learning?.running == nil ? 4 : 1))
            }
        }
        .alert("Not changed", isPresented: Binding(
            get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button("OK", role: .cancel) { model.error = nil }
        } message: { Text(model.error ?? "") }
    }

    private func runs(_ l: Admin.Learning) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Learning from what went wrong").font(.headline)
            if !l.available {
                Label("scripts/learn.sc is not found: a checkout of okay-mlx is wanted.",
                      systemImage: "exclamationmark.triangle").foregroundStyle(.orange)
            }
            ForEach(Self.kinds, id: \.kind) { k in run(k, l) }
            Divider()
            Toggle(isOn: Binding(get: { l.nightly }, set: { on in
                Task { await model.ask(["action": "nightly", "on": on]) } })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("Every night")
                    Text("Withdraws what did not help, then writes new lessons, when nobody uses the model.")
                        .font(.caption).foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .toggleStyle(.switch)
        }
        .learningCard()
    }

    private static let kinds: [(kind: String, name: LocalizedStringKey, about: LocalizedStringKey)] = [
        ("report", "Find mistakes", "What went wrong in the agents' sessions of 16 days."),
        ("compose", "Write lessons", "The model writes a lesson for each mistake that repeats; agents are told at once."),
        ("measure", "Measure", "Whether mistakes became fewer since agents are told."),
        ("weed", "Withdraw the useless", "Measures, and withdraws lessons that did not help. Yours are left."),
    ]

    @ViewBuilder
    private func run(_ k: (kind: String, name: LocalizedStringKey, about: LocalizedStringKey), _ l: Admin.Learning)
        -> some View {
        let last = l.runs.first { $0.kind == k.kind }
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(k.about).font(.callout)
                    if let last { Text(verbatim: state(last)).font(.caption).foregroundStyle(
                        last.status == "failed" ? .red : .secondary) }
                }
                Spacer()
                if l.running == k.kind {
                    ProgressView().controlSize(.small)
                    Button("Stop") { Task { await model.ask(["action": "stop"]) } }
                } else {
                    if let last, !last.output.isEmpty {
                        Button(shown == k.kind ? "Hide" : "Show") { shown = shown == k.kind ? nil : k.kind }
                    }
                    Button(k.name) { shown = k.kind; Task { await model.ask(["action": k.kind]) } }
                        .disabled(l.running != nil || !l.available)
                }
            }
            if shown == k.kind, let last, !last.output.isEmpty {
                ScrollView([.horizontal, .vertical]) {
                    Text(verbatim: last.output).font(.caption.monospaced()).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(maxHeight: 240)
                .padding(8).background(.quaternary.opacity(0.4), in: RoundedRectangle(cornerRadius: 8))
            }
        }
    }

    private func state(_ r: Admin.Learning.Run) -> String {
        let at = Date(timeIntervalSince1970: Double(r.finished > 0 ? r.finished : r.started) / 1000)
            .formatted(.relative(presentation: .named))
        switch r.status {
        case "running": return String(localized: "Running…")
        case "done": return String(localized: "Done \(at)")
        case "stopped": return String(localized: "Stopped \(at)")
        case "interrupted": return String(localized: "Interrupted: the server restarted")
        default: return String(localized: "Failed \(at)")
        }
    }

    private var teach: some View {
        HStack {
            TextField("A rule of your own, one sentence", text: $rule).textFieldStyle(.roundedBorder)
            Button("Tell every agent") {
                let said = rule
                rule = ""
                Task { await model.ask(["action": "teach", "rule": said]) }
            }
            .disabled(rule.trimmingCharacters(in: .whitespacesAndNewlines).count < 15)
        }
        .learningCard()
    }

    private func card(_ l: Admin.Lesson, @ViewBuilder _ buttons: () -> some View) -> some View {
        HStack(alignment: .top) {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: l.rule).textSelection(.enabled)
                Text(verbatim: "\(l.id) · \(l.added.prefix(10))").font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
            buttons()
        }
        .learningCard()
    }
}

private extension View {
    func learningCard() -> some View {
        padding(16).frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(nsColor: .controlBackgroundColor), in: RoundedRectangle(cornerRadius: 12))
    }
}
