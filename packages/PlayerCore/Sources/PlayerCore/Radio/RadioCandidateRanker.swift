import Foundation

/// v3 检索候选：真实曲库歌曲 + 检索来源（相似、当前兴趣歌手、诉求搜索…）。
public struct RadioRetrievedCandidate: Sendable {
    public var track: Track
    public var sources: Set<String>
    public var seedTitle: String
    public var retrievalRank: Int
    public var score: Double
    public var familiarity: String

    public init(
        track: Track,
        sources: Set<String>,
        seedTitle: String = "",
        retrievalRank: Int = 0,
        score: Double = 0,
        familiarity: String = ""
    ) {
        self.track = track
        self.sources = sources
        self.seedTitle = seedTitle
        self.retrievalRank = retrievalRank
        self.score = score
        self.familiarity = familiarity
    }

    public var key: String { track.radioStableKey }
    public var baseKey: String { track.radioBaseKey }
    public var artistKey: String { radioPrimaryArtistKey(track.artist) }
}

public enum RadioSources {
    public static let steer = "steer"
    public static let similar = "similar"
    public static let sessionArtist = "session-artist"
    public static let search = "search"
    public static let likedArtist = "liked-artist"
    public static let hot = "hot"
    public static let model = "model"

    public static func label(_ source: String) -> String {
        switch source {
        case steer: return "诉求搜索"
        case similar: return "相似"
        case sessionArtist: return "正在听的歌手"
        case search: return "最近搜索"
        case likedArtist: return "常听歌手"
        case hot: return "热榜"
        case model: return "模型补充"
        default: return source
        }
    }
}

/// 本地硬约束 + 启发式排序。模型不可用时它就是最终排序；模型可用时它负责把 100+ 首压缩到
/// 最值得让模型看的 ~40 首，并对模型结果做最终约束。
public struct RadioCandidateRanker: Sendable {
    public static let promptPoolSize = 40
    public static let minDurationMs = 60_000
    private static let noiseMarkers = ["dj版", "dj 版", "铃声", "伴奏", "(片段", "（片段", "试听", "0.8x", "1.2x", "降调", "升调", "demo", "助眠", "白噪音", "胎教", "冥想音乐", "抖音"]

    public init() {}

    public func filter(_ candidates: [RadioRetrievedCandidate], request: RadioRequest) -> [RadioRetrievedCandidate] {
        let context = request.context
        let blockedKeys = context.blockedKeys.union(request.avoidTrackKeys)
        let blockedIds = request.negativeTrackIds.union(request.avoidTrackIds)
        let rejectedArtists = request.rejectedArtistKeys
        let steerQuery = context.steer?.searchQuery ?? ""

        return candidates.filter { candidate in
            let track = candidate.track
            guard !track.title.trimmed.isEmpty, !track.artist.trimmed.isEmpty else { return false }
            guard !blockedIds.contains(track.id) else { return false }
            guard !blockedKeys.contains(candidate.baseKey), !blockedKeys.contains(candidate.key) else { return false }
            guard !rejectedArtists.contains(candidate.artistKey) else { return false }
            if track.durationMs > 0 && track.durationMs < Self.minDurationMs { return false }
            if Self.isLikelyNoise(track.title) { return false }
            // 内容农场常把搜索词原样写进歌名（如「轻音乐 放松（古筝静心纯音乐）」）。
            if !steerQuery.trimmed.isEmpty && track.title.localizedCaseInsensitiveContains(steerQuery) { return false }
            return true
        }
    }

    public func rank(_ candidates: [RadioRetrievedCandidate], request: RadioRequest) -> [RadioRetrievedCandidate] {
        let context = request.context
        let steer = context.steer
        let hotArtists = context.hotArtistKeys
        let knownArtists = Dictionary(request.tasteProfile.artists.map { ($0.key, $0) }, uniquingKeysWith: { first, _ in first })
        let favoriteArtists = Set(request.favoriteSample.map { radioPrimaryArtistKey($0.artist) })
        let prefersNovelty = steer?.prefersNovelty == true || request.boundaryState == .expanding

        let filtered = filter(candidates, request: request)
        var order: [String] = []
        var groups: [String: [RadioRetrievedCandidate]] = [:]
        for candidate in filtered {
            let key = candidate.baseKey.isEmpty ? candidate.key : candidate.baseKey
            if groups[key] == nil { order.append(key) }
            groups[key, default: []].append(candidate)
        }

        let merged: [RadioRetrievedCandidate] = order.compactMap { key in
            guard let duplicates = groups[key], var first = duplicates.min(by: { $0.retrievalRank < $1.retrievalRank }) else { return nil }
            first.sources = Set(duplicates.flatMap(\.sources))
            first.seedTitle = duplicates.compactMap { $0.seedTitle.trimmed.isEmpty ? nil : $0.seedTitle }.first ?? ""
            return first
        }

        return merged.map { candidate -> RadioRetrievedCandidate in
            var copy = candidate
            let sourcePrior = candidate.sources.map { Self.sourcePrior($0, hasSteer: steer != nil) }.max() ?? 0.0
            let multiSource = Double(max(0, candidate.sources.count - 1)) * 8.0
            let preference = request.tasteProfile.preference(for: candidate.track, now: request.nowMs)
            let artistStat = knownArtists[candidate.artistKey]
            let artistNet = artistStat.map { Double(min(10, max(-10, $0.netScore))) * 1.5 } ?? 0.0
            let hotArtistBonus = hotArtists.firstIndex(of: candidate.artistKey).map { 14.0 - Double($0) * 3.0 } ?? 0.0
            let negativeArtist = request.negativeArtistKeys.contains(candidate.artistKey) ? 25.0 : 0.0
            let isKnownArtist = artistStat != nil || favoriteArtists.contains(candidate.artistKey)
            let novelty = prefersNovelty && !isKnownArtist ? 12.0 : 0.0
            let familiarArtistPenalty = prefersNovelty && isKnownArtist ? 6.0 : 0.0
            let recentPlays = Double(context.playCountsByKey[candidate.baseKey] ?? 0)
            let overplayed = recentPlays * 6.0
            let rankPenalty = Double(min(30, candidate.retrievalRank)) * 0.4
            copy.score = sourcePrior + multiSource + artistNet + hotArtistBonus + novelty
                + preference.affinity * 0.4 + preference.intent * 0.5 - preference.fatigue * 0.5
                - negativeArtist - familiarArtistPenalty - overplayed - rankPenalty
            if request.favoriteKeys.contains(candidate.baseKey) { copy.familiarity = "收藏" }
            else if recentPlays > 0 || preference.affinity > 0 { copy.familiarity = "听过" }
            else if isKnownArtist { copy.familiarity = "熟悉歌手" }
            else { copy.familiarity = "新歌手" }
            return copy
        }.sorted { a, b in
            if a.score != b.score { return a.score > b.score }
            if a.retrievalRank != b.retrievalRank { return a.retrievalRank < b.retrievalRank }
            return a.key < b.key
        }
    }

    /// 给模型看的候选：按分数取前 N，同歌手最多 `perArtist` 首，保证模型有真正可选的多样性。
    public func shortlist(_ ranked: [RadioRetrievedCandidate], limit: Int = promptPoolSize, perArtist: Int = 4) -> [RadioRetrievedCandidate] {
        var counts: [String: Int] = [:]
        var result: [RadioRetrievedCandidate] = []
        for candidate in ranked {
            let count = counts[candidate.artistKey] ?? 0
            if count >= perArtist { continue }
            counts[candidate.artistKey] = count + 1
            result.append(candidate)
            if result.count >= limit { break }
        }
        return result
    }

    /// 按给定顺序组成一批：同一批同歌手最多 2 首，且不与上一首（含已在队列的最后一首）相邻。
    public func compose(_ ordered: [RadioRetrievedCandidate], existingQueue: [RadioRecommendation], maxCount: Int, perArtist: Int = 2) -> [RadioRetrievedCandidate] {
        let existingKeys = Set(existingQueue.map { $0.track.radioStableKey })
        let existingBaseKeys = Set(existingQueue.map { $0.track.radioBaseKey })
        let existingIds = Set(existingQueue.map { $0.track.id })
        var seen = Set<String>()
        var pool = ordered.filter {
            !existingIds.contains($0.track.id) && !existingKeys.contains($0.key) && !existingBaseKeys.contains($0.baseKey)
                && seen.insert($0.baseKey.isEmpty ? $0.key : $0.baseKey).inserted
        }
        var selected: [RadioRetrievedCandidate] = []
        var lastArtist = existingQueue.last.map { radioPrimaryArtistKey($0.track.artist) }
        var counts: [String: Int] = [:]
        while selected.count < maxCount && !pool.isEmpty {
            let index = pool.firstIndex { (counts[$0.artistKey] ?? 0) < perArtist && $0.artistKey != lastArtist }
                ?? pool.firstIndex { (counts[$0.artistKey] ?? 0) < perArtist }
            guard let index else { break }
            let next = pool.remove(at: index)
            selected.append(next)
            counts[next.artistKey] = (counts[next.artistKey] ?? 0) + 1
            lastArtist = next.artistKey
        }
        return selected
    }

    private static func sourcePrior(_ source: String, hasSteer: Bool) -> Double {
        switch source {
        case RadioSources.steer: return 40.0
        case RadioSources.similar: return hasSteer ? 22.0 : 32.0
        case RadioSources.sessionArtist: return hasSteer ? 18.0 : 28.0
        case RadioSources.search: return 20.0
        case RadioSources.likedArtist: return hasSteer ? 10.0 : 18.0
        case RadioSources.model: return 30.0
        case RadioSources.hot: return 4.0
        default: return 0.0
        }
    }

    private static func isLikelyNoise(_ title: String) -> Bool {
        let lower = title.lowercased()
        return noiseMarkers.contains { lower.contains($0) }
    }
}
