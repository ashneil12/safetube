import Foundation
import SQLite3
import SafeTubeCore

private let SQLITE_TRANSIENT = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

/// On-device cache of decisions, so each video is checked by the AI only once per set of rules.
/// Same tables as the Android app's SqliteVerdictStore.
final class SqliteVerdictStore: VerdictStore {
    static let shared = SqliteVerdictStore()

    struct HiddenVideo {
        let id: String
        let title: String
        let channel: String
        let reason: String
        let score: Double?
    }

    /// A video the parent (or, if allowed, the child) hid or allowed by hand. by is "parent" or "child".
    struct ParentChoice {
        let id: String
        let title: String
        let verdict: Verdict
        let by: String
    }

    private static let maxMemCache = 2000
    private var db: OpaquePointer?
    /// One connection, used from the engine's threads and the main thread; every call holds this.
    private let lock = NSRecursiveLock()
    private var scoreCache: [String: Score] = [:]
    private var overrideCache: [String: Verdict] = [:]
    private var overrideMissing: Set<String> = []
    private var metadataCache: [String: VideoInfo] = [:]
    private var metadataWritesSincePrune = 0

    private init() {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let path = dir.appendingPathComponent("verdicts.db").path
        if sqlite3_open_v2(path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil) != SQLITE_OK {
            db = nil
            sqlite3_open(":memory:", &db)
        }
        exec("PRAGMA journal_mode=WAL;")
        exec("PRAGMA synchronous=NORMAL;")
        exec("CREATE TABLE IF NOT EXISTS scores (id TEXT NOT NULL, hash TEXT NOT NULL, p REAL NOT NULL, reason TEXT, " +
             "title TEXT, ts INTEGER NOT NULL, PRIMARY KEY (id, hash))")
        exec("CREATE TABLE IF NOT EXISTS overrides (id TEXT PRIMARY KEY, verdict TEXT NOT NULL, title TEXT, ts INTEGER NOT NULL, " +
             "who TEXT NOT NULL DEFAULT 'parent')")
        exec("CREATE TABLE IF NOT EXISTS hidden (id TEXT PRIMARY KEY, title TEXT, channel TEXT, reason TEXT, p REAL, ts INTEGER NOT NULL)")
        exec("CREATE TABLE IF NOT EXISTS metadata (id TEXT PRIMARY KEY, title TEXT, channel TEXT, channelId TEXT, description TEXT)")
        exec("CREATE TABLE IF NOT EXISTS history (id TEXT PRIMARY KEY, title TEXT, channel TEXT, channelId TEXT, ts INTEGER NOT NULL)")
    }

    // ------------------------------------------------------------------ watch history

    struct Watched {
        let id: String
        let title: String
        let channel: String
        let channelId: String
        let ts: Int64
    }

    /// Remembers a watched video for the parent's list; the newest 300 are kept.
    func recordWatched(_ v: Watched) {
        lock.lock(); defer { lock.unlock() }
        run("INSERT OR REPLACE INTO history (id, title, channel, channelId, ts) VALUES (?, ?, ?, ?, ?)",
            [v.id, v.title, v.channel, v.channelId, v.ts])
        run("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY ts DESC LIMIT 300)", [])
    }

    func history(limit: Int = 100) -> [Watched] {
        query("SELECT id, title, channel, channelId, ts FROM history ORDER BY ts DESC LIMIT \(limit)", []) { s in
            Watched(id: text(s, 0), title: text(s, 1), channel: text(s, 2), channelId: text(s, 3), ts: sqlite3_column_int64(s, 4))
        }
    }

    func clearHistory() { run("DELETE FROM history", []) }

    // ------------------------------------------------------------------ VerdictStore

    func cachedScore(_ id: String, configHash: String) -> Score? {
        let key = "\(configHash)/\(id)"
        lock.lock(); defer { lock.unlock() }
        if let hit = scoreCache[key] { return hit }
        let found = query("SELECT p, reason FROM scores WHERE id = ? AND hash = ?", [id, configHash]) { s in
            Score(id, sqlite3_column_double(s, 0), text(s, 1))
        }.first
        if let found = found {
            if scoreCache.count >= SqliteVerdictStore.maxMemCache { scoreCache.removeAll(keepingCapacity: true) }
            scoreCache[key] = found
        }
        return found
    }

    func saveScore(_ score: Score, configHash: String, video: VideoInfo) {
        lock.lock(); defer { lock.unlock() }
        rememberMetadata(video)
        if scoreCache.count >= SqliteVerdictStore.maxMemCache { scoreCache.removeAll(keepingCapacity: true) }
        scoreCache["\(configHash)/\(score.id)"] = score
        run("INSERT OR REPLACE INTO scores (id, hash, p, reason, title, ts) VALUES (?, ?, ?, ?, ?, ?)",
            [score.id, configHash, score.p, score.reason, video.title, now()])
    }

    func parentOverride(_ id: String) -> Verdict? {
        lock.lock(); defer { lock.unlock() }
        if let hit = overrideCache[id] { return hit }
        if overrideMissing.contains(id) { return nil }
        let found = query("SELECT verdict FROM overrides WHERE id = ?", [id]) { s in Verdict(rawValue: text(s, 0)) }.first ?? nil
        if let found = found {
            if overrideCache.count >= SqliteVerdictStore.maxMemCache { overrideCache.removeAll(keepingCapacity: true) }
            overrideCache[id] = found
        } else {
            if overrideMissing.count >= SqliteVerdictStore.maxMemCache { overrideMissing.removeAll(keepingCapacity: true) }
            overrideMissing.insert(id)
        }
        return found
    }

    func setOverride(_ id: String, _ verdict: Verdict?) { setOverride(id, verdict, title: nil) }

    func setOverride(_ id: String, _ verdict: Verdict?, title: String?, by: String = "parent") {
        lock.lock(); defer { lock.unlock() }
        guard let verdict = verdict else {
            overrideCache.removeValue(forKey: id)
            overrideMissing.insert(id)
            run("DELETE FROM overrides WHERE id = ?", [id])
            return
        }
        overrideMissing.remove(id)
        overrideCache[id] = verdict
        let t = JSON.orNull(title ?? titleFor(id))
        run("INSERT OR REPLACE INTO overrides (id, verdict, title, ts, who) VALUES (?, ?, ?, ?, ?)",
            [id, verdict.rawValue, t, now(), by])
        if verdict == .allow { run("DELETE FROM hidden WHERE id = ?", [id]) }
    }

    func cachedVideoInfo(_ id: String) -> VideoInfo? {
        lock.lock(); defer { lock.unlock() }
        if let hit = metadataCache[id] { return hit }
        let found = query("SELECT title, channel, channelId, description FROM metadata WHERE id = ?", [id]) { s in
            VideoInfo(id, text(s, 0), text(s, 1), context: text(s, 3), channelId: text(s, 2))
        }.first
        if let found = found, !found.title.isBlank {
            if metadataCache.count >= SqliteVerdictStore.maxMemCache { metadataCache.removeAll(keepingCapacity: true) }
            metadataCache[id] = found
        }
        return found
    }

    func recordHidden(_ video: VideoInfo, _ decision: Decision) {
        rememberMetadata(video)
        let p = JSON.orNull(decision.score)
        run("INSERT OR REPLACE INTO hidden (id, title, channel, reason, p, ts) VALUES (?, ?, ?, ?, ?, ?)",
            [video.id, video.title, video.channel, decision.reason, p, now()])
    }

    // ------------------------------------------------------------------ parent screens

    func recentlyHidden(limit: Int = 100) -> [HiddenVideo] {
        query("SELECT id, title, channel, reason, p FROM hidden ORDER BY ts DESC LIMIT \(limit)", []) { s in
            HiddenVideo(id: text(s, 0), title: text(s, 1), channel: text(s, 2), reason: text(s, 3),
                        score: sqlite3_column_type(s, 4) == SQLITE_NULL ? nil : sqlite3_column_double(s, 4))
        }
    }

    func parentChoices() -> [ParentChoice] {
        query("SELECT id, title, verdict, who FROM overrides ORDER BY ts DESC", []) { s -> ParentChoice? in
            guard let v = Verdict(rawValue: text(s, 2)) else { return nil }
            let who = text(s, 3)
            return ParentChoice(id: text(s, 0), title: text(s, 1), verdict: v, by: who.isEmpty ? "parent" : who)
        }.compactMap { $0 }
    }

    func hiddenSince(_ ts: Int64) -> Int {
        query("SELECT COUNT(*) FROM hidden WHERE ts >= ?", [ts]) { s in Int(sqlite3_column_int64(s, 0)) }.first ?? 0
    }

    /// Forget AI scores and the hidden list (parent choices are kept).
    func clearDecisions() {
        lock.lock(); defer { lock.unlock() }
        scoreCache.removeAll(keepingCapacity: true)
        run("DELETE FROM scores", [])
        run("DELETE FROM hidden", [])
    }

    private func rememberMetadata(_ video: VideoInfo) {
        lock.lock(); defer { lock.unlock() }
        let existing = metadataCache[video.id] ?? query("SELECT title, channel, channelId, description FROM metadata WHERE id = ?", [video.id]) { s in
            VideoInfo(video.id, text(s, 0), text(s, 1), context: text(s, 3), channelId: text(s, 2))
        }.first
        let merged: VideoInfo
        if let prev = existing {
            merged = VideoInfo(
                video.id,
                video.title.isBlank ? prev.title : video.title,
                video.channel.isBlank ? prev.channel : video.channel,
                context: video.context.isBlank ? prev.context : video.context,
                channelId: video.channelId.isBlank ? prev.channelId : video.channelId
            )
        } else {
            merged = video
        }
        if !merged.title.isBlank {
            if metadataCache.count >= SqliteVerdictStore.maxMemCache { metadataCache.removeAll(keepingCapacity: true) }
            metadataCache[merged.id] = merged
        }
        run("INSERT OR REPLACE INTO metadata (id, title, channel, channelId, description) VALUES (?, ?, ?, ?, ?)",
            [merged.id, merged.title, merged.channel, merged.channelId, merged.context])
        metadataWritesSincePrune += 1
        if metadataWritesSincePrune >= 50 {
            metadataWritesSincePrune = 0
            run("DELETE FROM metadata WHERE id NOT IN (SELECT id FROM metadata ORDER BY rowid DESC LIMIT 1000)", [])
        }
    }

    /// Read the score only for current rules; old rule scores must not explain a new decision.
    func reviewDetails(_ id: String, settings: FilterSettings) -> [String: Any] {
        let hidden = recentlyHidden().first { $0.id == id }
        let history = history().first { $0.id == id }
        var result: [String: Any] = ["title": hidden?.title ?? history?.title ?? "",
            "channel": hidden?.channel ?? history?.channel ?? "", "channelId": history?.channelId ?? "",
            "description": "", "threshold": settings.strictness.blockAtOrAbove]
        if let metadata = query("SELECT title, channel, channelId, description FROM metadata WHERE id = ?", [id], { s in
            ["title": text(s, 0), "channel": text(s, 1), "channelId": text(s, 2), "description": text(s, 3)]
        }).first {
            for (key, value) in metadata where !value.isBlank { result[key] = value }
        }
        if let override = parentOverride(id) {
            result["source"] = DecisionSource.parent.rawValue
            result["reason"] = "Set by parent"
            result["verdict"] = override.rawValue
        } else if let score = cachedScore(id, configHash: settings.aiConfigHash()) {
            result["source"] = DecisionSource.ai.rawValue
            result["score"] = score.p
            result["reason"] = score.reason
            result["verdict"] = settings.strictness.verdictFor(score.p).rawValue
        } else if let hidden = hidden {
            result["reason"] = "Last recorded: " + hidden.reason
            result["historical"] = true
            result["source"] = "LAST_RECORDED"
            result["verdict"] = Verdict.block.rawValue
        }
        return result
    }

    private func titleFor(_ id: String) -> String? {
        query("SELECT title FROM hidden WHERE id = ? UNION ALL SELECT title FROM scores WHERE id = ? LIMIT 1", [id, id]) { s in
            sqlite3_column_type(s, 0) == SQLITE_NULL ? nil : text(s, 0)
        }.first ?? nil
    }

    // ------------------------------------------------------------------ SQLite plumbing

    private func now() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    private func exec(_ sql: String) {
        lock.lock(); defer { lock.unlock() }
        sqlite3_exec(db, sql, nil, nil, nil)
    }

    private func prepare(_ sql: String, _ args: [Any]) -> OpaquePointer? {
        var stmt: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else { return nil }
        for (i, a) in args.enumerated() {
            let idx = Int32(i + 1)
            switch a {
            case let s as String: sqlite3_bind_text(stmt, idx, s, -1, SQLITE_TRANSIENT)
            case let d as Double: sqlite3_bind_double(stmt, idx, d)
            case let n as Int64: sqlite3_bind_int64(stmt, idx, n)
            case let n as Int: sqlite3_bind_int64(stmt, idx, Int64(n))
            default: sqlite3_bind_null(stmt, idx)
            }
        }
        return stmt
    }

    private func run(_ sql: String, _ args: [Any]) {
        lock.lock(); defer { lock.unlock() }
        guard let stmt = prepare(sql, args) else { return }
        defer { sqlite3_finalize(stmt) }
        sqlite3_step(stmt)
    }

    private func query<T>(_ sql: String, _ args: [Any], _ row: (OpaquePointer) -> T) -> [T] {
        lock.lock(); defer { lock.unlock() }
        guard let stmt = prepare(sql, args) else { return [] }
        defer { sqlite3_finalize(stmt) }
        var out: [T] = []
        while sqlite3_step(stmt) == SQLITE_ROW { out.append(row(stmt)) }
        return out
    }
}

private func text(_ stmt: OpaquePointer, _ col: Int32) -> String {
    guard let c = sqlite3_column_text(stmt, col) else { return "" }
    return String(cString: c)
}
