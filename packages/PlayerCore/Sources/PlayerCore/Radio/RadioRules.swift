import Foundation

/// Deterministic port of Android's planner, seed selector, scorer and queue composer.
public enum RadioRules {
    public static func plan(favorites: [Track], history: RadioHistorySnapshot, session: RadioSession) -> RadioRequest {
        let recentScore = history.events.suffix(5).reduce(0) { $0 + ($1.type.isPositive ? $1.type.weight : -$1.type.weight) }
        let boundary: RadioBoundary
        if recentScore <= -4 || history.events.suffix(3).filter({ $0.type == .strongNegative }).count >= 2 { boundary = .recovering }
        else if history.events.last?.type == .strongPositive || history.events.last?.type == .replayPositive { boundary = .expanding }
        else { boundary = .balanced }
        return RadioRequest(boundaryState: boundary, waveTargets: boundary.targets,
            favoriteSeeds: seeds(favorites: favorites, history: history, session: session),
            positiveTrackIds: history.positiveTrackIds.union(session.favoritedTrackIds),
            negativeTrackIds: history.negativeTrackIds,
            avoidTrackIds: Set(session.queuedRecommendations.map { $0.track.id }).union(session.playedTrackIds)
                .union(session.unavailableTrackIds).union(history.recentTrackIds.prefix(15)),
            avoidArtistKeys: Set(history.recentArtistKeys.prefix(3)), positiveArtistKeys: history.positiveArtistKeys,
            negativeArtistKeys: history.negativeArtistKeys, avoidTrackKeys: Set(history.recentTrackKeys.prefix(15)), tasteProfile: history.tasteProfile, sessionFeedback: Array(history.events.filter { $0.timestampMs >= session.startedAtMs }.suffix(12)))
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
            let contextual = request.sessionFeedback.filter { $0.artistKey == artist }.suffix(3).reduce(0) {
                $0 + ($1.type == .strongNegative ? -12 : ($1.type == .mildNegative ? 0 : $1.type.weight * 6))
            }
            let modelScore = first.retrievalSources.contains("deepseek-ranked") ? max(0, 120 - first.sourceRank * 10) : 0
            let songPenalty = request.tasteProfile.tracks.contains { !$0.positive && $0.key == key } ? 5 : 0
            first.score = modelScore + contextual - songPenalty + seedScore + multiSeed + sources + metadata + positive + min(10, max(-10, taste)) * 2 - negative - recent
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
        var seedCounts: [String: Int] = [:]
        while !remaining.isEmpty && selected.count < maxCount {
            let minScore = (remaining.map(\.score).max() ?? 0) - 25
            let minSeedCount = remaining.flatMap(\.matchedSeedIds).map { seedCounts[$0, default: 0] }.min()
            let balance = minSeedCount.map { count in remaining.contains { candidate in
                candidate.score >= minScore && candidate.matchedSeedIds.contains { seedCounts[$0, default: 0] == count }
            } } ?? false
            func covers(_ candidate: RadioResolvedCandidate) -> Bool {
                !balance || (candidate.score >= minScore && candidate.matchedSeedIds.contains { seedCounts[$0, default: 0] == minSeedCount })
            }
            let strict = remaining.firstIndex { candidate in
                let artist = candidate.recommendation.track.artist.radioArtistKey
                return (artist.isEmpty || !recentArtists.suffix(2).contains(artist)) &&
                    (selected.count >= 3 || candidate.bucket != .surprise) && covers(candidate)
            }
            let relaxed = selected.count < 3 ? remaining.firstIndex { $0.bucket != .surprise && covers($0) } : nil
            let candidate = remaining.remove(at: strict ?? relaxed ?? 0)
            selected.append(candidate)
            for seed in candidate.matchedSeedIds { seedCounts[seed, default: 0] += 1 }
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
