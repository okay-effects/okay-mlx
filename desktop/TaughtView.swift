import LocalAuthentication
import SwiftUI

/// WHAT MODELS WERE TAUGHT, a person's side of it (okay-weft specs/abilities.md §4.1): calculators a model made, kept as
/// files by the gateway. Each is shown with its formula, inputs and a worked example; confirmed after the Mac has made
/// sure that a person is there (Touch ID or the password), taken out of use without that.
@MainActor
final class TaughtModel: ObservableObject {
    enum State { case waiting, confirmed, suspended }

    struct Place { let name, means, unit: String
        /// As the server writes it: a confirmation is this text, compared by the server with its own.
        var told: String { "\(name): \(means)\(unit.isEmpty ? ", a plain number" : ", in \(unit)")" }
        var shown: String {
            unit.isEmpty ? "\(name) — \(means)" : "\(name) — \(means), \(unit)"
        }
    }

    struct Entry: Identifiable {
        let file: URL
        let name, about, formula, question, example: String
        let inputs: [Place]
        let output: Place
        let suspended: String?
        let confirmed: String?
        var id: String { name }
        var definition: String {
            "\(output.told) = \(formula); \(inputs.map(\.told).joined(separator: "; "))"
        }
        var state: State {
            if suspended != nil { return .suspended }
            return confirmed == definition ? .confirmed : .waiting
        }
    }

    @Published private(set) var entries: [Entry] = []
    @Published var error: String?

    private let folder = FileManager.default.homeDirectoryForCurrentUser
        .appending(path: ".cache/weft/organs/calculators")

    func refresh() {
        let files = (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? []
        entries = files.filter { $0.pathExtension == "json" }.compactMap(Self.read)
            .sorted { ($0.state == .waiting ? 0 : 1, $0.name) < ($1.state == .waiting ? 0 : 1, $1.name) }
    }

    private static func fields(_ file: URL) -> [String: Any]? {
        (try? Data(contentsOf: file)).flatMap { try? JSONSerialization.jsonObject(with: $0) } as? [String: Any]
    }

    private static func read(_ file: URL) -> Entry? {
        guard let all = fields(file), let name = all["name"] as? String, let formula = all["formula"] as? String,
              let output = all["output"] as? [String: Any], let inputs = all["inputs"] as? [[String: Any]]
        else { return nil }
        func place(_ p: [String: Any]) -> Place {
            Place(name: p["name"] as? String ?? "", means: p["means"] as? String ?? "", unit: p["unit"] as? String ?? "")
        }
        let first = (all["cases"] as? [[String: Any]])?.first
        let values = first?["values"] as? [String: String] ?? [:]
        let given = inputs.compactMap { p in (p["name"] as? String).flatMap { n in values[n].map { "\(n) = \($0)" } } }
        let gives = first?["gives"] as? String ?? ""
        return Entry(file: file, name: name, about: all["about"] as? String ?? "", formula: formula,
                     question: first?["question"] as? String ?? "",
                     example: given.joined(separator: ", ") + (gives.isEmpty ? "" : " → \(gives)"),
                     inputs: inputs.map(place), output: place(output),
                     suspended: all["suspended"] as? String, confirmed: all["confirmed"] as? String)
    }

    /// Confirms what is on the screen: a definition changed since is another one and waits again.
    func confirm(_ entry: Entry) async {
        let context = LAContext()
        do {
            let reason = String(localized: "confirm the calculator “\(entry.name)”")
            guard try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) else { return }
            write(entry) { $0["confirmed"] = entry.definition; $0["suspended"] = nil }
        } catch let e as LAError where [.userCancel, .appCancel, .systemCancel].contains(e.code) {
        } catch { self.error = error.localizedDescription }
    }

    func suspend(_ entry: Entry) {
        write(entry) { $0["suspended"] = "by a person, in the panel"; $0["confirmed"] = nil }
    }

    private func write(_ entry: Entry, _ change: (inout [String: Any]) -> Void) {
        do {
            guard var all = Self.fields(entry.file) else { throw CocoaError(.fileReadCorruptFile) }
            change(&all)
            try JSONSerialization.data(withJSONObject: all).write(to: entry.file, options: .atomic)
        } catch { self.error = error.localizedDescription }
        refresh()
    }
}

struct TaughtView: View {
    @StateObject private var model = TaughtModel()

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text("Calculators a model has made. One you have not confirmed is used too, and its answers say so.")
                    .font(.callout).foregroundStyle(.secondary)
                if model.entries.isEmpty {
                    Text("None yet: a model makes one when it is asked to learn a kind of question.")
                        .foregroundStyle(.secondary)
                }
                ForEach(model.entries) { card($0) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        // another process writes the files: read again while the tab is open
        .task { while !Task.isCancelled { model.refresh(); try? await Task.sleep(for: .seconds(4)) } }
        .alert("Not changed", isPresented: Binding(get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button("OK", role: .cancel) { model.error = nil }
        } message: { Text(model.error ?? "") }
    }

    private func card(_ e: TaughtModel.Entry) -> some View {
        VStack(alignment: .leading, spacing: 9) {
            HStack {
                Text(e.name).font(.headline).textSelection(.enabled)
                Spacer()
                state(e)
            }
            Text(e.about).font(.callout).foregroundStyle(.secondary)
            Text("\(e.output.name) = \(e.formula)").font(.title3.monospaced()).textSelection(.enabled)
            VStack(alignment: .leading, spacing: 2) {
                ForEach(e.inputs, id: \.name) { Text($0.shown) }
                Text(e.output.shown)
            }
            .font(.callout)
            if !e.question.isEmpty {
                VStack(alignment: .leading, spacing: 2) {
                    Text(e.question)
                    Text(e.example).monospacedDigit()
                }
                .font(.caption).foregroundStyle(.secondary).textSelection(.enabled)
            }
            if let why = e.suspended { Text("Not used: \(why)").font(.caption).foregroundStyle(.red) }
            HStack {
                if e.state != .confirmed {
                    Button("The formula is right") { Task { await model.confirm(e) } }.buttonStyle(.borderedProminent)
                }
                if e.state != .suspended { Button("Do not use") { model.suspend(e) } }
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(nsColor: .controlBackgroundColor), in: RoundedRectangle(cornerRadius: 12))
    }

    @ViewBuilder
    private func state(_ e: TaughtModel.Entry) -> some View {
        switch e.state {
        case .waiting: Label("Waits for you", systemImage: "questionmark.circle").foregroundStyle(.orange)
        case .confirmed: Label("Confirmed", systemImage: "checkmark.seal.fill").foregroundStyle(.green)
        case .suspended: Label("Not used", systemImage: "nosign").foregroundStyle(.red)
        }
    }
}
