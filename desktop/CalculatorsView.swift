import Charts
import LocalAuthentication
import SwiftUI

/// THE CALCULATORS, all of them, in a person's hands (okay-weft specs/abilities.md §4.2): what each is, how it is used,
/// and what only a person does — confirms one a model made (after Touch ID or the password), takes one out of use, puts
/// it back, removes it, switches a built-in one off. The gateway tells what there is; it takes no request that changes
/// one, for any program can send it: the changes are written here, to the files it reads.
@MainActor
final class CalculatorsModel: ObservableObject {
    @Published private(set) var all: Admin.Calculators?
    @Published private(set) var unread: String?
    @Published var error: String?
    /// The model at work on a calculator, and what it said of the last one.
    @Published private(set) var making = false
    @Published var made: String?

    private let admin: Admin
    private let root = FileManager.default.homeDirectoryForCurrentUser.appending(path: ".cache/weft/organs")

    init(endpoint: String) { admin = Admin(endpoint: endpoint) }

    func refresh() async {
        do { all = try await admin.calculators(); unread = nil } catch { unread = error.localizedDescription }
    }

    func attempt(_ name: String, _ values: [String: String]) async -> Result<String, InstallFailure> {
        do { return try await admin.tryCalculator(name, values) }
        catch { return .failure(InstallFailure(error.localizedDescription)) }
    }

    func make(_ question: String, _ answer: String) {
        making = true
        made = nil
        Task {
            do { made = try await admin.makeCalculator(question, answer) }
            catch { self.error = error.localizedDescription }
            making = false
            await refresh()
        }
    }

    /// Confirms what is on the screen: a definition changed since is another one and waits again.
    func confirm(_ c: Admin.Calculator) async {
        let context = LAContext()
        do {
            let reason = String(localized: "confirm the calculator “\(c.name)”")
            guard try await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) else { return }
        } catch let e as LAError where [.userCancel, .appCancel, .systemCancel].contains(e.code) { return
        } catch { self.error = error.localizedDescription; return }
        await change {
            if c.kind == "relation" { try self.lines("unconfirmed.txt") { $0.filter { $0 != c.name } } }
            else { try self.write(c) { $0["confirmed"] = c.definition; $0["suspended"] = nil } }
        }
    }

    func suspend(_ c: Admin.Calculator) async {
        await change { try self.write(c) { $0["suspended"] = "by a person, in the panel"; $0["confirmed"] = nil } }
    }

    /// Used again, and unconfirmed: it was taken out for a reason.
    func restore(_ c: Admin.Calculator) async {
        await change { try self.write(c) { $0["suspended"] = nil; $0["confirmed"] = nil } }
    }

    /// Its file is kept in `removed/`.
    func remove(_ c: Admin.Calculator) async {
        await change {
            let removed = self.root.appending(path: "calculators/removed")
            try FileManager.default.createDirectory(at: removed, withIntermediateDirectories: true)
            let kept = removed.appending(path: "\(c.name).json")
            if FileManager.default.fileExists(atPath: kept.path) { try FileManager.default.removeItem(at: kept) }
            try FileManager.default.moveItem(at: self.file(c), to: kept)
        }
    }

    func turn(_ c: Admin.Calculator, on: Bool) async {
        await change { try self.lines("off.txt") { $0.filter { $0 != c.name } + (on ? [] : [c.name]) } }
    }

    private func file(_ c: Admin.Calculator) -> URL { root.appending(path: "calculators/\(c.name).json") }

    private func change(_ act: () throws -> Void) async {
        do { try act() } catch { self.error = error.localizedDescription }
        await refresh()
    }

    private func write(_ c: Admin.Calculator, _ change: (inout [String: Any]) -> Void) throws {
        guard var fields = try JSONSerialization.jsonObject(with: Data(contentsOf: file(c))) as? [String: Any]
        else { throw CocoaError(.fileReadCorruptFile) }
        change(&fields)
        try JSONSerialization.data(withJSONObject: fields).write(to: file(c), options: .atomic)
    }

    private func lines(_ name: String, _ change: ([String]) -> [String]) throws {
        let url = root.appending(path: name)
        let now = (try? String(contentsOf: url, encoding: .utf8)) ?? ""
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        try change(now.split(separator: "\n").map(String.init)).map { $0 + "\n" }.joined()
            .write(to: url, atomically: true, encoding: .utf8)
    }
}

struct CalculatorsView: View {
    private enum Filter: String, CaseIterable {
        case all = "All", waiting = "Waiting", made = "Made", builtIn = "Built in", unused = "Never used"
    }
    private enum Order: String, CaseIterable { case uses = "By use", recent = "By last use", name = "By name" }

    @StateObject private var model: CalculatorsModel
    @State private var filter = Filter.all
    @State private var order = Order.uses
    @State private var search = ""
    @State private var open: Set<String> = []
    @State private var teaching = false
    @State private var removing: Admin.Calculator?

    init(endpoint: String) { _model = StateObject(wrappedValue: CalculatorsModel(endpoint: endpoint)) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                if let all = model.all {
                    MessagesCard(messages: all.messages)
                    bar(all.calculators)
                    if model.making {
                        HStack { ProgressView().controlSize(.small); Text("The model is making a calculator…") }
                            .foregroundStyle(.secondary)
                    }
                    if let said = model.made {
                        HStack(alignment: .top) {
                            Text(said).font(.callout).textSelection(.enabled)
                            Spacer()
                            Button("Close") { model.made = nil }
                        }
                        .panelCard()
                    }
                    let shown = shown(all.calculators)
                    if shown.isEmpty { Text("None here.").foregroundStyle(.secondary) }
                    ForEach(shown) { c in
                        CalculatorCard(calculator: c, model: model, open: open.contains(c.id), toggle: { toggle(c.id) },
                                       remove: { removing = c })
                    }
                } else if model.unread == nil { ProgressView() }
                if let why = model.unread {
                    Label(why, systemImage: "exclamationmark.triangle").foregroundStyle(.orange)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .task { while !Task.isCancelled { await model.refresh(); try? await Task.sleep(for: .seconds(4)) } }
        .sheet(isPresented: $teaching) { TeachSheet { model.make($0, $1) } }
        .alert("Not changed", isPresented: Binding(
            get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button("OK", role: .cancel) { model.error = nil }
        } message: { Text(model.error ?? "") }
        .confirmationDialog("Remove the calculator?", isPresented: Binding(
            get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { c in
            Button("Remove \(c.name)", role: .destructive) { Task { await model.remove(c) } }
        } message: { _ in Text("It is not used any more. Its file is kept in calculators/removed.") }
    }

    private func toggle(_ id: String) { if open.remove(id) == nil { open.insert(id) } }

    private func bar(_ all: [Admin.Calculator]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Picker("Show", selection: $filter) {
                ForEach(Filter.allCases, id: \.self) { f in
                    let name = String(localized: String.LocalizationValue(f.rawValue))
                    Text(verbatim: "\(name) \(all.filter { belongs($0, f) }.count)").tag(f)
                }
            }
            .pickerStyle(.segmented).labelsHidden()
            HStack {
                TextField("Search", text: $search).textFieldStyle(.roundedBorder)
                Picker("Order", selection: $order) {
                    ForEach(Order.allCases, id: \.self) { Text(LocalizedStringKey($0.rawValue)).tag($0) }
                }
                .labelsHidden().fixedSize()
                Button("Make one…") { teaching = true }.disabled(model.making)
            }
        }
    }

    private func belongs(_ c: Admin.Calculator, _ f: Filter) -> Bool {
        switch f {
        case .all: true
        case .waiting: c.state == "waiting"
        case .made: c.kind == "made" || c.kind == "relation"
        case .builtIn: c.kind != "made" && c.kind != "relation"
        case .unused: c.usage.uses == 0
        }
    }

    private func shown(_ all: [Admin.Calculator]) -> [Admin.Calculator] {
        let found = all.filter { c in
            belongs(c, filter) && (search.isEmpty || c.name.localizedCaseInsensitiveContains(search)
                || c.about.localizedCaseInsensitiveContains(search))
        }
        switch order {
        case .uses: return found.sorted { ($1.usage.uses, $0.name) < ($0.usage.uses, $1.name) }
        case .recent: return found.sorted { ($1.usage.last, $0.name) < ($0.usage.last, $1.name) }
        case .name: return found.sorted { $0.name < $1.name }
        }
    }
}

/// What came of the messages looked at, and the last thirty days of them.
private struct MessagesCard: View {
    let messages: Admin.Messages

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Messages looked at").font(.headline)
            if messages.looked == 0 {
                Text("None yet: they are counted from now on, never what they say.").foregroundStyle(.secondary)
            } else {
                HStack(alignment: .top, spacing: 24) {
                    number("In all", messages.looked, nil)
                    number("Answered exactly", messages.answer, messages.answer_millis)
                    number("Values computed for the model", messages.findings, messages.findings_millis)
                    number("Nothing to compute", messages.nothing, messages.nothing_millis)
                }
                DaysChart(days: messages.days).frame(height: 70)
                Text(messages.clients.map { "\($0.client) \($0.uses)" }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(.secondary)
            }
        }
        .panelCard()
    }

    private func number(_ title: LocalizedStringKey, _ n: Int, _ millis: Int64?) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text("\(n)").font(.title2.weight(.semibold)).monospacedDigit()
            Text(title).font(.caption).foregroundStyle(.secondary)
            if let millis, n > 0 { Text("usually \(seconds(millis))").font(.caption).foregroundStyle(.secondary) }
        }
    }
}

/// Uses a day, today the last.
private struct DaysChart: View {
    let days: [Int]
    var body: some View {
        let today = Calendar.current.startOfDay(for: .now)
        Chart(Array(days.enumerated()), id: \.offset) { i, n in
            BarMark(x: .value("Day", Calendar.current.date(byAdding: .day, value: i - days.count + 1, to: today)!,
                              unit: .day),
                    y: .value("Uses", n))
        }
        .chartYAxis { AxisMarks(values: .automatic(desiredCount: 2)) }
    }
}

private func seconds(_ millis: Int64) -> String {
    let s = Double(millis) / 1000
    return String(localized: "\(s < 10 ? String(format: "%.1f", s) : String(format: "%.0f", s)) s")
}

/// One calculator: a line with its state and use; opened, all that is known of it and what can be done.
private struct CalculatorCard: View {
    let calculator: Admin.Calculator
    let model: CalculatorsModel
    let open: Bool
    let toggle: () -> Void
    let remove: () -> Void
    @State private var values: [String: String] = [:]
    @State private var gives: String?
    @State private var wrong: String?

    private var c: Admin.Calculator { calculator }
    private var u: Admin.Usage { calculator.usage }

    var body: some View {
        VStack(alignment: .leading, spacing: 9) {
            Button(action: toggle) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Image(systemName: open ? "chevron.down" : "chevron.right")
                            .font(.caption).foregroundStyle(.secondary)
                        Text(c.name).font(.headline)
                        Spacer()
                        state
                    }
                    Text(c.about).font(.callout).foregroundStyle(.secondary)
                    Text(use).font(.caption).monospacedDigit().foregroundStyle(.secondary)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            if open { details }
        }
        .panelCard()
    }

    private var use: String {
        guard u.uses > 0 else { return String(localized: "Never used") }
        let last = Date(timeIntervalSince1970: Double(u.last) / 1000).formatted(.relative(presentation: .named))
        let usual = seconds(u.millis)
        return String(localized: "Used \(u.uses) times, \(u.answered) with a result · usually \(usual) · last \(last)")
    }

    @ViewBuilder private var details: some View {
        if let m = c.made {
            Text("\(m.output.name) = \(m.formula)").font(.title3.monospaced()).textSelection(.enabled)
            VStack(alignment: .leading, spacing: 2) {
                ForEach(m.inputs, id: \.name) { Text(told($0)) }
                Text(told(m.output))
            }
            .font(.callout)
            ForEach(Array(m.cases.enumerated()), id: \.offset) { _, x in
                VStack(alignment: .leading, spacing: 2) {
                    Text(x.question)
                    let given = m.inputs.compactMap { i in x.values[i.name].map { "\(i.name) = \($0)" } }
                    Text(given.joined(separator: ", ") + (x.gives.map { " → \($0)" } ?? "")).monospacedDigit()
                }
                .font(.caption).foregroundStyle(.secondary).textSelection(.enabled)
            }
            attempt(m)
            if let why = m.suspended { Text("Not used: \(why)").font(.caption).foregroundStyle(.red) }
        }
        if u.uses > 0 {
            DaysChart(days: u.days).frame(height: 60)
            Text("""
                For a whole message \(u.whole), for a part \(u.part), asked by the model \(u.asked). \
                A program instead \(u.program), nothing \(u.refused).
                """)
                .font(.caption).foregroundStyle(.secondary)
            Text(u.clients.map { "\($0.client) \($0.uses)" }.joined(separator: " · "))
                .font(.caption).foregroundStyle(.secondary)
        }
        actions
    }

    private func told(_ p: Admin.Calculator.Place) -> String {
        "\(p.name) — \(p.means)" + (p.unit.isEmpty ? "" : ", \(p.unit)")
    }

    private func attempt(_ m: Admin.Calculator.Made) -> some View {
        HStack {
            ForEach(m.inputs, id: \.name) { i in
                TextField(i.unit.isEmpty ? i.name : "\(i.name), \(i.unit)",
                          text: Binding(get: { values[i.name] ?? "" }, set: { values[i.name] = $0 }))
                    .textFieldStyle(.roundedBorder).frame(maxWidth: 150)
            }
            Button("Try") {
                Task {
                    switch await model.attempt(c.name, values) {
                    case .success(let r): gives = r; wrong = nil
                    case .failure(let e): wrong = e.localizedDescription; gives = nil
                    }
                }
            }
            .disabled(m.inputs.contains { (values[$0.name] ?? "").isEmpty })
            if let gives { Text("→ \(gives)").monospacedDigit().textSelection(.enabled) }
            if let wrong { Text(wrong).font(.caption).foregroundStyle(.orange) }
        }
    }

    @ViewBuilder private var actions: some View {
        HStack {
            switch c.kind {
            case "made":
                if c.state != "confirmed" {
                    Button("The formula is right") { Task { await model.confirm(c) } }.buttonStyle(.borderedProminent)
                }
                if c.state == "suspended" { Button("Use again, unconfirmed") { Task { await model.restore(c) } } }
                else { Button("Do not use") { Task { await model.suspend(c) } } }
                Spacer()
                Button("Remove…", role: .destructive, action: remove)
            case "relation":
                Button("The examples are right") { Task { await model.confirm(c) } }.buttonStyle(.borderedProminent)
            case "solver", "domain":
                Toggle("Used", isOn: Binding(
                    get: { c.state == "on" }, set: { on in Task { await model.turn(c, on: on) } }))
                    .toggleStyle(.switch)
            default:
                Text("Always on: it takes what the others do not.").font(.caption).foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder private var state: some View {
        switch c.state {
        case "waiting": Label("Waits for you", systemImage: "questionmark.circle").foregroundStyle(.orange)
        case "confirmed": Label("Confirmed", systemImage: "checkmark.seal.fill").foregroundStyle(.green)
        case "suspended": Label("Not used", systemImage: "nosign").foregroundStyle(.red)
        case "off": Label("Off", systemImage: "nosign").foregroundStyle(.red)
        default: Label("Built-in", systemImage: "checkmark.seal").foregroundStyle(.secondary)
        }
    }
}

/// A calculator asked of the model: a question of the kind, and its answer if it is known.
private struct TeachSheet: View {
    let make: (String, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var question = ""
    @State private var answer = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Make a calculator").font(.headline)
            Text("""
                Give one question of the kind, with all its values. The model writes the formula, code checks it, \
                and it waits for you.
                """)
                .font(.callout).foregroundStyle(.secondary)
            TextEditor(text: $question).font(.body).frame(height: 90)
                .overlay(RoundedRectangle(cornerRadius: 6).stroke(.quaternary))
            TextField("Its right answer, if you know it", text: $answer).textFieldStyle(.roundedBorder)
            HStack {
                Spacer()
                Button("Cancel", role: .cancel) { dismiss() }
                Button("Make") { make(question, answer); dismiss() }
                    .buttonStyle(.borderedProminent)
                    .disabled(question.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .padding(20)
        .frame(width: 460)
    }
}

private extension View {
    func panelCard() -> some View {
        padding(16).frame(maxWidth: .infinity, alignment: .leading)
            .background(Color(nsColor: .controlBackgroundColor), in: RoundedRectangle(cornerRadius: 12))
    }
}
