import Foundation

/// The server's /admin API: the model in memory, loading and unloading it.
struct Admin: Sendable {
    let endpoint: String

    struct Loaded: Decodable, Sendable {
        let model: String
        let adapter: String?
        let bytes: Int64
        let mixture: Bool
        let expert_slots: Int
        let since: Int64
    }

    struct Generation: Decodable, Sendable {
        let prompt_tokens: Int
        let cached_tokens: Int
        let prefill_ms: Int64
        let tokens: Int
        let decode_per_second: Double
        // the decode's time (gateways from 2026-12-15): a short answer is shown by it, not by tokens a second
        let decode_ms: Int64?
        let at: Int64
    }

    struct Going: Decodable, Sendable, Hashable {
        let model: String
        let client: String
        let prompt_tokens: Int
        let cached_tokens: Int
        let tokens: Int
        let millis: Int64
        let per_second: Double
        /// The prompt fed so far and its length (absent from servers before 2026-12-08).
        let prefill_done: Int?
        let prefill_total: Int?

        /// The prompt's share read, while it is read: 0...1.
        var prefill: Double? {
            guard prompt_tokens < 0, let done = prefill_done, let total = prefill_total, total > 0 else { return nil }
            return Double(done) / Double(total)
        }
    }

    struct PrefixCache: Decodable, Sendable {
        let memory_entries: Int
        let memory_bytes: Int64
        let disk_entries: Int
        let disk_bytes: Int64
    }

    struct Status: Decodable, Sendable {
        let loaded: Loaded?
        let last_model: String
        let loading: String?
        let switching: Bool
        let running: Int
        let mlx_active_bytes: Int64
        let idle_seconds: Int64
        let memory_room_bytes: Int64
        let memory_pressure: Int
        let unload_after_minutes: Int
        let last_generation: Generation?
        /// The generations going on (absent from servers before 2026-11-14).
        let generations: [Going]?
        /// Heavy requests waiting for room, and the prefix cache (absent from servers before 2026-12-08).
        let waiting: Int?
        let prefix_cache: PrefixCache?

        /// The room a model would have: what is free, and the loaded model's own memory (it is let go first).
        var room: Int64 {
            memory_room_bytes + max(0, min(mlx_active_bytes, loaded?.bytes ?? 0))
        }
    }

    private struct Failure: Decodable { let error: String }

    func status() async throws -> Status {
        try await call("GET", "/admin/status", nil, timeout: 3)
    }

    /// A calculator of the abilities (okay-weft specs/abilities.md §4.2) with how it is used. `kind`: made by a model, a
    /// relation taught, a domain, a solver, a program; `state`: waiting, confirmed, suspended, or on and off.
    struct Calculator: Decodable, Sendable, Identifiable {
        struct Place: Decodable, Sendable { let name, means, unit: String }
        struct Case: Decodable, Sendable { let question: String; let values: [String: String]; let gives: String? }
        struct Made: Decodable, Sendable {
            let formula: String
            let inputs: [Place]
            let output: Place
            let cases: [Case]
            let suspended: String?
        }
        let name, kind, about, state: String
        let usage: Usage
        let definition: String?
        let made: Made?
        var id: String { "\(kind)/\(name)" }
    }

    struct Client: Decodable, Sendable { let client: String; let uses: Int }

    /// The uses of one calculator: how they were asked and ended, the usual time, the last, each of the last days.
    struct Usage: Decodable, Sendable {
        let uses, answered, program, refused, whole, part, asked: Int
        let millis, last: Int64
        let days: [Int]
        let clients: [Client]
    }

    /// The messages the abilities looked at, and what came of them.
    struct Messages: Decodable, Sendable {
        let looked, nothing, answer, findings: Int
        let nothing_millis, answer_millis, findings_millis, since: Int64
        let days: [Int]
        let clients: [Client]
    }

    struct Calculators: Decodable, Sendable { let messages: Messages; let calculators: [Calculator] }

    func calculators() async throws -> Calculators {
        try await call("GET", "/admin/calculators", nil, timeout: 5)
    }

    /// A made calculator worked out on values, no model asked.
    func tryCalculator(_ name: String, _ values: [String: String]) async throws -> Result<String, InstallFailure> {
        let said: [String: String] = try await call("POST", "/admin/calculators",
                                                    ["action": "try", "name": name, "values": values], timeout: 10)
        return said["gives"].map { .success($0) } ?? .failure(InstallFailure(said["wrong"] ?? ""))
    }

    /// The model asked to make a calculator for a question of a kind; what it says of it.
    func makeCalculator(_ question: String, _ answer: String) async throws -> String {
        var body = ["action": "make", "question": question]
        if !answer.isEmpty { body["answer"] = answer }
        let said: [String: String] = try await call("POST", "/admin/calculators", body, timeout: 600)
        return said["said"] ?? ""
    }

    /// The learning (specs/learning-panel.md): each run's last time and words, what runs now, whether it is done by night.
    struct Learning: Decodable, Sendable {
        struct Run: Decodable, Sendable { let kind, status, output: String; let started, finished: Int64 }
        let available, nightly: Bool
        let running: String?
        let runs: [Run]
    }

    /// The texts taught to the model's PLE rows (`/admin/ple`): the job now or last, and those made.
    struct Ple: Decodable, Sendable {
        struct Job: Decodable, Sendable {
            let name, model, status, message: String
            let steps, of: Double
            let trainLoss, heldBefore, heldAfter: Double?
            enum CodingKeys: String, CodingKey {
                case name, model, status, message, steps, of
                case trainLoss = "train_loss", heldBefore = "held_loss_before", heldAfter = "held_loss_after"
            }
        }
        struct Recipe: Decodable, Sendable {
            let from, source: String?
            let epochs, heldBefore, heldAfter: Double?
            enum CodingKeys: String, CodingKey {
                case from, source, epochs, heldBefore = "held_loss_before", heldAfter = "held_loss_after"
            }
        }
        struct Made: Decodable, Sendable { let name: String; let recipe: Recipe? }
        let job: Job?
        let made: [Made]
    }

    func ple() async throws -> Ple { try await call("GET", "/admin/ple", nil, timeout: 5) }

    /// A text to teach (or `stop`): refused with the gateway's reason.
    func pleTrain(_ body: [String: any Sendable]) async throws {
        let _: Ple.Job = try await call("POST", "/admin/ple", body, timeout: 60)
    }

    func pleForget(_ name: String) async throws {
        let _: [String: String] = try await call("POST", "/admin/ple/forget", ["name": name], timeout: 10)
    }

    /// A lesson of the gateway's store. `told`: as its own `Lessons.told`.
    struct Lesson: Decodable, Sendable, Identifiable {
        let id, scope, rule, status, added: String
        var live: Bool { ["Active", "Proposed", "NeedsReview"].contains(status) }
        var told: Bool { scope == "global" && (status == "Active" || status == "Proposed") }
    }
    private struct Lessons: Decodable { let lessons: [Lesson] }

    func learning() async throws -> Learning { try await call("GET", "/admin/learn", nil, timeout: 5) }

    func lessons() async throws -> [Lesson] {
        let all: Lessons = try await call("GET", "/admin/lessons", nil, timeout: 5)
        return all.lessons
    }

    func learn(_ body: [String: any Sendable]) async throws {
        let said: [String: String] = try await call("POST", "/admin/learn", body, timeout: 10)
        if let wrong = said["wrong"] { throw InstallFailure(wrong) }
    }

    func retire(_ id: String) async throws {
        let _: Ack = try await call("POST", "/admin/lessons",
                                    ["action": "retire", "id": id, "reason": "by a person, in the panel"], timeout: 10)
    }

    /// The models the gateway runs on Weft (okay-weft): `weft/<repo>` ids of its /v1/models, none when it has no Weft.
    func weftModels() async -> [String] {
        guard let url = URL(string: endpoint + "/v1/models") else { return [] }
        var request = URLRequest(url: url)
        request.timeoutInterval = 3
        guard let (data, _) = try? await URLSession.shared.data(for: request),
              let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let list = root["data"] as? [[String: Any]] else { return [] }
        return list.compactMap { $0["id"] as? String }.filter { $0.hasPrefix("weft/") }
    }

    func load(_ model: String, reload: Bool = false) async throws {
        let _: [String: String] = try await call("POST", "/admin/load", ["model": model, "reload": reload], timeout: 600)
    }

    private struct Ack: Decodable {}

    /// Every generation stopped, every request waiting dropped.
    func cancelAll() async throws {
        let _: Ack = try await call("POST", "/admin/cancel", [:], timeout: 30)
    }

    /// The hot experts a layer by hand (0: all of them).
    func setSlots(_ slots: Int) async throws {
        let _: Ack = try await call("POST", "/admin/slots", ["slots": slots], timeout: 120)
    }

    /// The prefix cache written to disk now (`persist`), or the memory's copies dropped (`clear`).
    func prefixes(_ action: String) async throws {
        let _: Ack = try await call("POST", "/admin/prefixes", ["action": action], timeout: 120)
    }

    func unload(force: Bool = false) async throws {
        let _: [String: Bool] = try await call("POST", "/admin/unload", ["force": force], timeout: 60)
    }

    private func call<T: Decodable>(
        _ method: String, _ path: String, _ body: [String: Any]?, timeout: TimeInterval
    ) async throws -> T {
        var request = URLRequest(url: URL(string: endpoint + path)!, cachePolicy: .reloadIgnoringLocalCacheData,
                                 timeoutInterval: timeout)
        request.httpMethod = method
        if let body {
            request.httpBody = try JSONSerialization.data(withJSONObject: body)
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await URLSession.shared.data(for: request)
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else {
            if code == 404 && (["/admin/status", "/admin/calculators", "/admin/learn"].contains(path)) {
                throw InstallFailure(String(localized: "This server is older than the panel: update the server."))
            }
            let message = (try? JSONDecoder().decode(Failure.self, from: data))?.error ?? "HTTP \(code)"
            throw InstallFailure(message)
        }
        return try JSONDecoder().decode(T.self, from: data)
    }
}
