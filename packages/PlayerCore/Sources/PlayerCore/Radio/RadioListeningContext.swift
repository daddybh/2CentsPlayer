import Foundation

/// 用户明确表达的收听诉求：预设（放松、粤语…）或一句自定义描述。
public struct RadioSteer: Codable, Equatable, Sendable {
    public var label: String
    public var prompt: String
    public var searchQuery: String
    public var prefersNovelty: Bool
    public var setAtMs: Int64

    public init(label: String, prompt: String, searchQuery: String = "", prefersNovelty: Bool = false, setAtMs: Int64 = RadioClock.nowMs) {
        self.label = label
        self.prompt = prompt
        self.searchQuery = searchQuery
        self.prefersNovelty = prefersNovelty
        self.setAtMs = setAtMs
    }

    public func isActive(at nowMs: Int64) -> Bool {
        !label.trimmed.isEmpty && nowMs >= setAtMs && nowMs - setAtMs <= Self.ttlMs
    }

    public static let ttlMs: Int64 = 6 * 60 * 60 * 1000
    public static let maxCustomLength = 60

    public static let presets: [RadioSteer] = [
        RadioSteer(label: "放松", prompt: "轻松舒缓、低能量、适合放松休息", searchQuery: "轻音乐 放松", setAtMs: 0),
        RadioSteer(label: "专注", prompt: "无人声或人声很少、平稳不抢注意力、适合工作学习", searchQuery: "纯音乐 专注", setAtMs: 0),
        RadioSteer(label: "提神", prompt: "节奏明快、能量高、让人精神起来", searchQuery: "节奏感 燃", setAtMs: 0),
        RadioSteer(label: "粤语", prompt: "以粤语歌曲为主", searchQuery: "粤语经典", setAtMs: 0),
        RadioSteer(label: "怀旧", prompt: "90 年代到 00 年代的经典老歌", searchQuery: "经典老歌", setAtMs: 0),
        RadioSteer(label: "新鲜感", prompt: "多推荐我没听过的歌手和歌曲，熟悉歌手少一点，但风格要在我能接受的范围", searchQuery: "", prefersNovelty: true, setAtMs: 0),
    ]

    public static func custom(_ text: String, nowMs: Int64) -> RadioSteer {
        let trimmed = String(text.trimmed.prefix(maxCustomLength))
        return RadioSteer(label: trimmed, prompt: trimmed, searchQuery: String(trimmed.prefix(24)), setAtMs: nowMs)
    }

    public static func preset(_ label: String, nowMs: Int64) -> RadioSteer? {
        guard var found = presets.first(where: { $0.label == label }) else { return nil }
        found.setAtMs = nowMs
        return found
    }
}

public struct RadioContextTrack: Equatable, Sendable {
    public var title: String
    public var artist: String
    public var timestampMs: Int64
    public var origin: String

    public init(title: String, artist: String, timestampMs: Int64, origin: String = "unknown") {
        self.title = title
        self.artist = artist
        self.timestampMs = timestampMs
        self.origin = origin
    }

    public var key: String { radioBaseTrackKey(title: title, artist: artist) }
    public var artistKey: String { radioPrimaryArtistKey(artist) }
}

/// 电台 v3 的「此刻」理解：把普通播放与电台播放、搜索、跳过合成一份有界的近期上下文。
public struct RadioListeningContext: Sendable {
    public var nowMs: Int64
    public var steer: RadioSteer?
    public var recentCompletions: [RadioContextTrack]
    public var recentEarlySkips: [RadioContextTrack]
    public var recentSearches: [String]
    public var searchTimes: [String: Int64]
    public var hotArtistKeys: [String]
    public var coldArtistKeys: Set<String>
    public var heardRecentlyKeys: Set<String>
    public var suppressedKeys: Set<String>
    public var unplayableKeys: Set<String>
    public var playCountsByKey: [String: Int]
    /// 近期播放过的歌曲键 → 曲库 ID，用于把普通播放的听完歌曲当作相似检索种子。
    public var trackIdsByKey: [String: String]

    public init(
        nowMs: Int64 = RadioClock.nowMs,
        steer: RadioSteer? = nil,
        recentCompletions: [RadioContextTrack] = [],
        recentEarlySkips: [RadioContextTrack] = [],
        recentSearches: [String] = [],
        searchTimes: [String: Int64] = [:],
        hotArtistKeys: [String] = [],
        coldArtistKeys: Set<String> = [],
        heardRecentlyKeys: Set<String> = [],
        suppressedKeys: Set<String> = [],
        unplayableKeys: Set<String> = [],
        playCountsByKey: [String: Int] = [:],
        trackIdsByKey: [String: String] = [:]
    ) {
        self.nowMs = nowMs
        self.steer = steer
        self.recentCompletions = recentCompletions
        self.recentEarlySkips = recentEarlySkips
        self.recentSearches = recentSearches
        self.searchTimes = searchTimes
        self.hotArtistKeys = hotArtistKeys
        self.coldArtistKeys = coldArtistKeys
        self.heardRecentlyKeys = heardRecentlyKeys
        self.suppressedKeys = suppressedKeys
        self.unplayableKeys = unplayableKeys
        self.playCountsByKey = playCountsByKey
        self.trackIdsByKey = trackIdsByKey
    }

    /// 不能再进入本轮候选的歌曲键（跨音源、跨版本，见 `radioBaseTrackKey`）。
    public var blockedKeys: Set<String> {
        heardRecentlyKeys.union(suppressedKeys).union(unplayableKeys)
    }
}

public func radioPrimaryArtistKey(_ artist: String) -> String {
    (artist.components(separatedBy: CharacterSet(charactersIn: ",、/&，")).first ?? "")
        .trimmingCharacters(in: .whitespacesAndNewlines)
        .lowercased()
}

private let radioBracketedRegex = try! NSRegularExpression(pattern: #"[(（\[【][^)）\]】]*[)）\]】]"#)

/// 版本无关的歌曲键：去掉括号内的版本说明（Live、DEMO 版、综艺片尾曲…）。
/// 用于「听过/跳过/放不了」的拦截，避免同一首歌换个版本又被推回来。
public func radioBaseTrackKey(title: String, artist: String) -> String {
    let range = NSRange(title.startIndex..., in: title)
    let withoutBrackets = radioBracketedRegex.stringByReplacingMatches(in: title, range: range, withTemplate: " ")
    let beforeDash = withoutBrackets.components(separatedBy: " - ").first ?? withoutBrackets
    let base = beforeDash.normalizedForMatch
    if base.isEmpty {
        let stableTitle = title.normalizedForMatch
        return stableTitle.isEmpty ? "" : "\(stableTitle)::\(radioPrimaryArtistKey(artist).normalizedForMatch)"
    }
    return "\(base)::\(radioPrimaryArtistKey(artist).normalizedForMatch)"
}

extension Track {
    public var radioBaseKey: String { radioBaseTrackKey(title: title, artist: artist) }
}

public enum RadioListeningContextBuilder {
    public static let hourMs: Int64 = 60 * 60 * 1000
    public static let dayMs: Int64 = 24 * hourMs
    public static let contextWindowMs: Int64 = 3 * hourMs
    public static let searchWindowMs: Int64 = 6 * hourMs
    public static let heardRecentlyMs: Int64 = 12 * hourMs
    public static let earlySkipSuppressMs: Int64 = 14 * dayMs
    public static let midSkipSuppressMs: Int64 = 3 * dayMs
    public static let repeatedSkipSuppressMs: Int64 = 30 * dayMs
    public static let earlySkipMs: Int64 = 30_000

    private static let positiveKinds: Set<String> = ["POSITIVE", "STRONG_POSITIVE", "REPLAY_POSITIVE"]

    public static func build(
        nowMs: Int64,
        memory: PreferenceMemory?,
        events: [RadioFeedbackEvent],
        exposures: [RadioExposure],
        unplayableKeys: Set<String> = [],
        steer: RadioSteer? = nil
    ) -> RadioListeningContext {
        let evidence = ((memory?.today ?? []) + (memory?.summaries ?? []))
            .filter { $0.lastMs <= nowMs && !$0.subject.trimmed.isEmpty }

        struct Signal {
            let kind: String
            let title: String
            let artist: String
            let timestampMs: Int64
            let stage: String
            let origin: String
            let count: Int
            var key: String { radioBaseTrackKey(title: title, artist: artist) }
            var artistKey: String { radioPrimaryArtistKey(artist) }
            func toContextTrack() -> RadioContextTrack {
                RadioContextTrack(title: title, artist: artist, timestampMs: timestampMs, origin: origin)
            }
        }

        var rawSignals: [Signal] = []
        for e in evidence where e.kind != "search" && e.kind != "steer" {
            rawSignals.append(Signal(
                kind: e.kind,
                title: e.subject,
                artist: e.artist,
                timestampMs: e.lastMs,
                stage: stageOf(heardMs: e.observedPlayedMs ?? e.positionMs, durationMs: e.durationMs),
                origin: e.origin ?? "unknown",
                count: e.count
            ))
        }
        for e in events where !e.title.trimmed.isEmpty {
            rawSignals.append(Signal(
                kind: e.type.rawValue,
                title: e.title,
                artist: e.artist,
                timestampMs: e.timestampMs,
                stage: stageOf(heardMs: e.observedPlayedMs ?? e.positionMs, durationMs: e.durationMs),
                origin: e.origin,
                count: 1
            ))
        }

        var seenSignalKeys = Set<String>()
        let signals = rawSignals.filter {
            seenSignalKeys.insert("\($0.kind)|\($0.key)|\($0.timestampMs / 1000)").inserted
        }

        var undoAtByKey: [String: Int64] = [:]
        for item in evidence where item.kind == "undoNegative" {
            let key = radioBaseTrackKey(title: item.subject, artist: item.artist)
            undoAtByKey[key] = max(undoAtByKey[key] ?? Int64.min, item.lastMs)
        }

        let skipSignals = signals.filter { ($0.kind == "MILD_NEGATIVE" || $0.kind == "STRONG_NEGATIVE") && $0.timestampMs > (undoAtByKey[$0.key] ?? Int64.min) }
        let skipsByKey = Dictionary(grouping: skipSignals, by: \.key)
        var suppressed = Set<String>()
        for (key, skips) in skipsByKey where !key.isEmpty {
            let singleHit = skips.contains { skip in
                let age = nowMs - skip.timestampMs
                if skip.kind == "STRONG_NEGATIVE" { return age <= repeatedSkipSuppressMs }
                if skip.stage == "early" { return age <= earlySkipSuppressMs }
                if skip.stage == "late" { return false }
                return age <= midSkipSuppressMs
            }
            let repeated = skips.filter { $0.stage != "late" && nowMs - $0.timestampMs <= repeatedSkipSuppressMs }.count >= 2
            if singleHit || repeated { suppressed.insert(key) }
        }

        var heardRecently = Set<String>()
        for exposure in exposures where nowMs >= exposure.timestampMs && nowMs - exposure.timestampMs <= heardRecentlyMs {
            let key = exposureKey(exposure)
            if !key.isEmpty { heardRecently.insert(key) }
        }
        for signal in signals where nowMs >= signal.timestampMs && nowMs - signal.timestampMs <= heardRecentlyMs && (positiveKinds.contains(signal.kind) || signal.kind == "play") {
            if !signal.key.isEmpty { heardRecently.insert(signal.key) }
        }

        let windowStart = nowMs - contextWindowMs
        let windowSignals = signals.filter { $0.timestampMs >= windowStart && $0.timestampMs <= nowMs }

        var seenCompletions = Set<String>()
        let completions = windowSignals
            .filter { positiveKinds.contains($0.kind) || ($0.kind == "MILD_NEGATIVE" && $0.stage == "late") }
            .sorted { $0.timestampMs > $1.timestampMs }
            .filter { !$0.key.isEmpty && seenCompletions.insert($0.key).inserted }

        var seenEarlySkips = Set<String>()
        let earlySkips = windowSignals
            .filter { ($0.kind == "MILD_NEGATIVE" && $0.stage == "early") || $0.kind == "STRONG_NEGATIVE" }
            .sorted { $0.timestampMs > $1.timestampMs }
            .filter { !$0.key.isEmpty && seenEarlySkips.insert($0.key).inserted }
            .filter { skip in !completions.contains { $0.key == skip.key && $0.timestampMs > skip.timestampMs } }

        var completionCountByArtist: [String: Int] = [:]
        for item in completions { completionCountByArtist[item.artistKey, default: 0] += 1 }

        let strongArtists = Set(windowSignals.filter { $0.kind == "REPLAY_POSITIVE" || $0.kind == "STRONG_POSITIVE" }.map(\.artistKey))
        let hotArtists = completionCountByArtist
            .filter { !$0.key.isEmpty && ($0.value >= 2 || strongArtists.contains($0.key)) }
            .sorted { $0.value == $1.value ? $0.key < $1.key : $0.value > $1.value }
            .map(\.key)

        let earlySkipsByArtist = Dictionary(grouping: earlySkips, by: \.artistKey)
        let coldArtists = Set(earlySkipsByArtist.compactMap { artist, skips -> String? in
            guard !artist.isEmpty, skips.count >= 2, (completionCountByArtist[artist] ?? 0) == 0 else { return nil }
            return artist
        })

        let searchEvidence = evidence
            .filter { $0.kind == "search" && nowMs >= $0.lastMs && nowMs - $0.lastMs <= searchWindowMs }
            .sorted { $0.lastMs > $1.lastMs }
        let searches = Array(searchEvidence.map { $0.subject.trimmed }.filter { !$0.isEmpty }.orderedUnique.prefix(3))
        var searchTimes: [String: Int64] = [:]
        for query in searches {
            if let match = searchEvidence.first(where: { $0.subject.trimmed == query }) {
                searchTimes[query] = match.lastMs
            }
        }

        var playCounts: [String: Int] = [:]
        for exposure in exposures where nowMs >= exposure.timestampMs && nowMs - exposure.timestampMs <= 3 * dayMs {
            let key = exposureKey(exposure)
            if !key.isEmpty { playCounts[key, default: 0] += 1 }
        }

        var trackIds: [String: String] = [:]
        for exposure in exposures.sorted(by: { $0.timestampMs < $1.timestampMs }) {
            let key = exposureKey(exposure)
            if !key.isEmpty { trackIds[key] = exposure.trackId }
        }

        return RadioListeningContext(
            nowMs: nowMs,
            steer: steer?.isActive(at: nowMs) == true ? steer : nil,
            recentCompletions: Array(completions.prefix(10).map { $0.toContextTrack() }),
            recentEarlySkips: Array(earlySkips.prefix(8).map { $0.toContextTrack() }),
            recentSearches: searches,
            searchTimes: searchTimes,
            hotArtistKeys: Array(hotArtists.prefix(4)),
            coldArtistKeys: coldArtists,
            heardRecentlyKeys: heardRecently,
            suppressedKeys: suppressed,
            unplayableKeys: unplayableKeys,
            playCountsByKey: playCounts,
            trackIdsByKey: trackIds
        )
    }

    private static func exposureKey(_ exposure: RadioExposure) -> String {
        !exposure.title.trimmed.isEmpty ? radioBaseTrackKey(title: exposure.title, artist: exposure.artist) : exposure.stableTrackKey
    }

    public static func stageOf(heardMs: Int64?, durationMs: Int64?) -> String {
        guard let heard = heardMs else { return "unknown" }
        let duration = durationMs ?? 0
        if duration > 0 && Double(heard) / Double(duration) >= 0.7 { return "late" }
        return heard < earlySkipMs ? "early" : "middle"
    }
}
