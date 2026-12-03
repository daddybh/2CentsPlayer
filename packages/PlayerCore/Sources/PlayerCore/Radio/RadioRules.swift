import Foundation

/// Deterministic port of Android's planner, seed selector, scorer and queue composer.
public enum RadioRules {
    public static func plan(favorites: [Track], history: RadioHistorySnapshot, session: RadioSession, includeSessionExclusions: Bool = false) -> RadioRequest {
        let context = history.listeningContext
        let sessionEvents = history.events.filter { $0.timestampMs >= session.startedAtMs }
        let scoringEvents = includeSessionExclusions ? sessionEvents : history.events
        let recentScore = scoringEvents.suffix(5).reduce(0) { $0 + ($1.type.isPositive ? $1.type.weight : -$1.type.weight) }
        let boundary: RadioBoundary
        if session.consecutiveEarlySkips >= 2 || recentScore <= -4 || scoringEvents.suffix(3).filter({ $0.type == .strongNegative }).count >= 2 {
            boundary = .recovering
        } else if context.steer?.prefersNovelty == true || scoringEvents.last?.type == .strongPositive || scoringEvents.last?.type == .replayPositive {
            boundary = .expanding
        } else {
            boundary = .balanced
        }

        let favoriteSeeds = seeds(favorites: favorites, history: history, session: session)
        var avoidIds = Set(session.queuedRecommendations.map { $0.track.id }).union(session.unavailableTrackIds)
        if includeSessionExclusions {
            avoidIds.formUnion(session.skippedTrackIds)
            avoidIds.formUnion(session.playedTrackIds)
            avoidIds.formUnion(session.discardedTrackIds)
        }

        return RadioRequest(
            boundaryState: boundary,
            waveTargets: boundary.targets,
            favoriteSeeds: favoriteSeeds,
            positiveTrackIds: history.positiveTrackIds.union(session.favoritedTrackIds),
            negativeTrackIds: history.negativeTrackIds,
            avoidTrackIds: avoidIds,
            avoidArtistKeys: Set(history.recentArtistKeys.prefix(3)),
            positiveArtistKeys: history.positiveArtistKeys,
            negativeArtistKeys: history.negativeArtistKeys,
            avoidTrackKeys: Set(session.queuedRecommendations.map { $0.track.radioStableKey }),
            tasteProfile: history.tasteProfile,
            sessionFeedback: Array(sessionEvents.suffix(12)),
            artistEvidence: artistEvidence(history.events),
            nowMs: history.evaluatedAtMs,
            context: context,
            similarSeeds: buildSimilarSeeds(context: context, favorites: favorites, favoriteSeeds: favoriteSeeds, session: session),
            rejectedArtistKeys: session.rejectedArtistKeys.union(context.coldArtistKeys),
            consecutiveEarlySkips: session.consecutiveEarlySkips,
            sessionPlayedCount: session.playedTrackIds.count,
            favoriteKeys: Set(favorites.map(\.radioBaseKey)),
            favoriteSample: sampleFavorites(favorites: favorites, seeds: favoriteSeeds)
        )
    }

    private static func buildSimilarSeeds(context: RadioListeningContext, favorites: [Track], favoriteSeeds: [Track], session: RadioSession) -> [Track] {
        var favoritesByKey: [String: Track] = [:]
        for fav in favorites { favoritesByKey[fav.radioBaseKey] = fav }
        let rejected = session.rejectedArtistKeys.union(context.coldArtistKeys)
        var seenRecentArtists = Set<String>()
        let recent = context.recentCompletions.compactMap { completion -> Track? in
            guard !rejected.contains(completion.artistKey) else { return nil }
            if let fav = favoritesByKey[completion.key] { return fav }
            if let id = context.trackIdsByKey[completion.key] {
                let source: TrackSource = id.hasPrefix("kuwo:") ? .kuwo : .netease
                let prefix = "\(source.rawValue):"
                let sourceId = id.hasPrefix(prefix) ? String(id.dropFirst(prefix.count)) : id
                return Track(source: source, sourceId: sourceId, title: completion.title, artist: completion.artist)
            }
            return nil
        }.filter { $0.source == .netease && seenRecentArtists.insert(radioPrimaryArtistKey($0.artist)).inserted }

        var seenIds = Set<String>()
        let combined = Array(recent.prefix(2)) + favoriteSeeds.filter { !rejected.contains(radioPrimaryArtistKey($0.artist)) }
        return Array(combined.filter { seenIds.insert($0.id).inserted }.prefix(3))
    }

    private static func sampleFavorites(favorites: [Track], seeds: [Track]) -> [Track] {
        var seen = Set<String>()
        return Array((seeds + Array(favorites.prefix(12))).filter { seen.insert($0.id).inserted }.prefix(14))
    }

    private static func artistEvidence(_ events: [RadioFeedbackEvent]) -> String {
        Dictionary(grouping: events, by: \.artistKey).values.sorted { ($0.map(\.timestampMs).max() ?? 0) > ($1.map(\.timestampMs).max() ?? 0) }.prefix(20).compactMap { group in
            guard let latest = group.max(by: { $0.timestampMs < $1.timestampMs }) else { return nil }
            let distinct = Dictionary(grouping: group, by: \.trackId).values.compactMap { $0.max(by: { $0.timestampMs < $1.timestampMs }) }
            let skips = distinct.filter { $0.type == .mildNegative }.count
            let dislikes = distinct.filter { $0.type == .strongNegative }.count
            let positives = distinct.filter { $0.type.isPositive }.count
            return "\(latest.artistKey) | 不同歌曲：普通跳过=\(skips) 明确不喜欢=\(dislikes) 正向=\(positives) | 最近=\(latest.type.rawValue) \(latest.title) timestampMs=\(latest.timestampMs)"
        }.joined(separator: "\n")
    }

    public static func seeds(favorites: [Track], history: RadioHistorySnapshot, session: RadioSession, maximum: Int = 3) -> [Track] {
        guard !favorites.isEmpty, maximum > 0 else { return [] }
        var latest: [String: RadioFeedbackType] = [:]
        for event in history.events { latest[event.trackId] = event.type }
        let recent = session.recentSeedIds.isEmpty ? session.usedSeedIds : session.recentSeedIds
        struct Seed { let track: Track; let score: Int; let adjusted: Int; let index: Int; let negativeArtist: Bool }
        let eligible = favorites.filter { !history.negativeTrackIds.contains($0.id) && !session.skippedTrackIds.contains($0.id) }
        let scored: [Seed] = eligible.enumerated().map { index, track in
            let artist = track.artist.radioArtistKey
            let feedback: Int
            switch latest[track.id] { case .strongPositive: feedback = 45; case .replayPositive: feedback = 40; case .positive: feedback = 30; default: feedback = 0 }
            let negativeArtist = history.negativeArtistKeys.contains(artist)
            let taste = history.tasteProfile.artists.first { $0.key == artist }?.netScore ?? 0
            let order = 20 * (favorites.count - 1 - index) / max(1, favorites.count - 1)
            let score = order + feedback + (session.favoritedTrackIds.contains(track.id) ? 35 : 0)
                + (negativeArtist ? -25 : 0) + min(8, max(-8, taste)) * 4
            let penalty = recent.firstIndex(of: track.id).map { 35 + $0 * 5 } ?? 0
            return Seed(track: track, score: score, adjusted: score - penalty, index: index, negativeArtist: negativeArtist)
        }
        var seen = Set<String>()
        let ranked = scored.sorted {
            if $0.adjusted != $1.adjusted { return $0.adjusted > $1.adjusted }
            if $0.score != $1.score { return $0.score > $1.score }
            if $0.index != $1.index { return $0.index < $1.index }
            return $0.track.id < $1.track.id
        }.filter { seen.insert($0.track.artist.radioArtistKey.isEmpty ? $0.track.id : $0.track.artist.radioArtistKey).inserted }
        var selected = Array(ranked.prefix(maximum))
        if !selected.contains(where: { $0.track.source == .netease && !$0.track.sourceId.isEmpty }),
           let seed = ranked.first(where: { !$0.negativeArtist && $0.track.source == .netease && !$0.track.sourceId.isEmpty }) {
            selected = Array(selected.dropLast()) + [seed]
        }
        return selected.map(\.track)
    }

    public static func score(_ candidates: [RadioResolvedCandidate], request: RadioRequest) -> [RadioResolvedCandidate] {
        let excluded = request.negativeTrackIds.union(request.avoidTrackIds)
        let eligible = candidates.filter { !excluded.contains($0.recommendation.track.id) && !request.avoidTrackKeys.contains($0.recommendation.track.radioStableKey) }
        var keys: [String] = []
        var groups: [String: [RadioResolvedCandidate]] = [:]
        for candidate in eligible {
            let key = candidate.stableKey.isEmpty ? candidate.recommendation.track.radioQueueKey : candidate.stableKey
            if groups[key] == nil { keys.append(key) }
            groups[key, default: []].append(candidate)
        }
        return keys.compactMap { key -> RadioResolvedCandidate? in
            guard let group = groups[key], var first = group.first else { return nil }
            first.matchedSeedIds = Set(group.flatMap(\.matchedSeedIds))
            first.retrievalSources = Set(group.flatMap(\.retrievalSources))
            first.sourceRank = group.map(\.sourceRank).min() ?? Int.max
            let track = first.recommendation.track
            let artist = track.artist.radioArtistKey
            let seedRank = request.favoriteSeeds.firstIndex { first.matchedSeedIds.contains($0.id) }
            let seedScore = seedRank.flatMap { [40, 30, 20].indices.contains($0) ? [40, 30, 20][$0] : nil } ?? 0
            let multiSeed = max(0, first.matchedSeedIds.count - 1) * 15
            let sources = max(0, first.retrievalSources.count - 1) * 10
            let metadata = !track.sourceId.isEmpty && !track.title.isEmpty && !track.artist.isEmpty ? 5 : 0
            let positive = request.positiveArtistKeys.contains(artist) ? 12 : 0
            let negative = request.negativeArtistKeys.contains(artist) ? 25 : 0
            let recent = request.avoidArtistKeys.contains(artist) ? 20 : 0
            let taste = request.tasteProfile.artists.first { $0.key == artist }?.netScore ?? 0
            let preference = request.tasteProfile.preference(for: track, now: request.nowMs)
            let contextual = request.tasteProfile.memory != nil ? 0 : request.sessionFeedback.filter { $0.artistKey == artist }.suffix(3).reduce(0) {
                $0 + ($1.type == .strongNegative ? -12 : ($1.type == .mildNegative ? 0 : $1.type.weight * 6))
            }
            let modelScore = first.retrievalSources.contains("deepseek-ranked") ? max(0, 120 - first.sourceRank * 10) : 0
            let songPenalty = request.tasteProfile.tracks.contains { !$0.positive && $0.key == key } ? 5 : 0
            first.score = preference.adjustment + modelScore + contextual - songPenalty + seedScore + multiSeed + sources + metadata + positive + min(10, max(-10, taste)) * 2 - negative - (request.tasteProfile.memory == nil ? recent : 0)
            first.intentScore = Int(preference.intent)
            first.stableKey = key
            return first
        }.sorted(by: rankBefore)
    }

    public static func compose(existing: [RadioRecommendation], candidates: [RadioResolvedCandidate], boundary: RadioBoundary) -> [RadioResolvedCandidate] {
        let maxCount = boundary == .recovering ? 4 : 6
        let existingIds = Set(existing.map { $0.track.id })
        let existingKeys = Set(existing.map { $0.track.radioQueueKey })
        var recentArtists = existing.suffix(2).map { $0.track.artist.radioArtistKey }.filter { !$0.isEmpty }
        var seen = Set<String>()
        var remaining = candidates.filter {
            !existingIds.contains($0.recommendation.track.id) && !existingKeys.contains($0.recommendation.track.radioQueueKey)
                && seen.insert($0.stableKey.isEmpty ? $0.recommendation.track.radioQueueKey : $0.stableKey).inserted
        }.sorted(by: rankBefore)
        var selected: [RadioResolvedCandidate] = []
        while !remaining.isEmpty && selected.count < maxCount {
            func adjusted(_ candidate: RadioResolvedCandidate) -> Int {
                let artist = candidate.recommendation.track.artist.radioArtistKey
                let repetitions = recentArtists.suffix(4).filter { !$0.isEmpty && $0 == artist }.count
                let diversity = repetitions * (24 - min(18, max(0, candidate.intentScore)))
                let transition = selected.count < 3 && candidate.bucket == .surprise ? 12 : 0
                let covered = candidate.matchedSeedIds.filter { seed in selected.contains { $0.matchedSeedIds.contains(seed) } }.count
                return candidate.score - diversity - transition - covered * 8
            }
            let index = remaining.indices.reduce(0) { adjusted(remaining[$1]) > adjusted(remaining[$0]) ? $1 : $0 }
            let candidate = remaining.remove(at: index)
            selected.append(candidate)
            let artist = candidate.recommendation.track.artist.radioArtistKey
            if !artist.isEmpty { recentArtists.append(artist) }
        }

        return selected
    }

    private static func rankBefore(_ a: RadioResolvedCandidate, _ b: RadioResolvedCandidate) -> Bool {
        if a.score != b.score { return a.score > b.score }
        if a.sourceRank != b.sourceRank { return a.sourceRank < b.sourceRank }
        let aKey = a.stableKey.isEmpty ? a.recommendation.track.radioQueueKey : a.stableKey
        let bKey = b.stableKey.isEmpty ? b.recommendation.track.radioQueueKey : b.stableKey
        return aKey < bKey
    }
}
