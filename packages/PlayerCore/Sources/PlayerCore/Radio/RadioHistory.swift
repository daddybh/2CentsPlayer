import Foundation

/// Pure state, persisted by the app. Limits and expiration match Android RadioHistoryStore.
public struct RadioHistory: Codable, Equatable, Sendable {
    public var events: [RadioFeedbackEvent] = []
    public var exposures: [RadioExposure] = []
    public var recentSeedIds: [String] = []
    public var tasteProfile = TasteProfile()
    public init() {}

    public mutating func snapshot(now: Int64) -> RadioHistorySnapshot {
        prune(now: now)
        let effective = events.filter { $0.type != .mildNegative || $0.timestampMs >= now - 7 * RadioClock.dayMs }
        var latest: [String: RadioFeedbackEvent] = [:]
        for event in events { latest[event.trackId] = event }
        let latestEffective = latest.values.filter { $0.type != .mildNegative || $0.timestampMs >= now - 7 * RadioClock.dayMs }
        var result = RadioHistorySnapshot()
        result.events = effective
        for event in latestEffective {
            if event.type.isPositive { result.positiveTrackIds.insert(event.trackId) }
            else if event.type == .strongNegative { result.negativeTrackIds.insert(event.trackId) }
        }
        for (artist, group) in Dictionary(grouping: latestEffective, by: \.artistKey) {
            let positive = group.filter { $0.type.isPositive }.reduce(0) { $0 + $1.type.weight }
            let negatives = group.filter { !$0.type.isPositive }
            let negative = negatives.reduce(0) { $0 + $1.type.weight }
            if (negatives.count >= 3 || negatives.filter { $0.type == .strongNegative }.count >= 2) && negative > positive { result.negativeArtistKeys.insert(artist) }
            else if positive > 0 { result.positiveArtistKeys.insert(artist) }
        }
        let signals = effective.map { ($0.trackId, $0.artistKey, $0.timestampMs, "") }
            + exposures.map { ($0.trackId, $0.artistKey, $0.timestampMs, $0.stableTrackKey) }
        let recent = signals.enumerated().sorted { $0.element.2 == $1.element.2 ? $0.offset < $1.offset : $0.element.2 > $1.element.2 }.map(\.element)
        result.recentTrackIds = recent.map { $0.0 }.orderedUnique
        result.recentArtistKeys = recent.map { $0.1 }.orderedUnique
        result.recentTrackKeys = recent.map { $0.3 }.filter { !$0.isEmpty }.orderedUnique
        result.tasteProfile = tasteProfile
        return result
    }

    public mutating func record(_ event: RadioFeedbackEvent, inRadio: Bool, now: Int64) {
        if inRadio { events.append(event); prune(now: now) }
        let key = event.artistKey.isEmpty ? event.artist.radioArtistKey : event.artistKey
        let previous = tasteProfile.tracks.filter { $0.artist.radioArtistKey == key }.sorted { $0.lastUpdatedMs > $1.lastUpdatedMs }
        let skipped = previous.prefix { !$0.positive }.filter { $0.key != "\(event.title.normalizedForMatch)::\(event.artist.radioArtistKey.normalizedForMatch)" }
        if !key.isEmpty && (event.type != .mildNegative || skipped.count >= 2) {
            let index = tasteProfile.artists.firstIndex { $0.key == key }
            var stat = index.map { tasteProfile.artists[$0] } ?? TasteArtist(key: key, name: event.artist.trimmingCharacters(in: .whitespacesAndNewlines))
            if stat.name.isEmpty { stat.name = event.artist.trimmingCharacters(in: .whitespacesAndNewlines) }
            if event.type.isPositive { stat.positiveScore = min(999, stat.positiveScore + event.type.weight) }
            else { stat.negativeScore = min(999, stat.negativeScore + event.type.weight) }
            stat.lastUpdatedMs = max(stat.lastUpdatedMs, now)
            if let index { tasteProfile.artists[index] = stat } else { tasteProfile.artists.append(stat) }
        }
        if !event.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            let key = "\(event.title.normalizedForMatch)::\(event.artist.radioArtistKey.normalizedForMatch)"
            let index = tasteProfile.tracks.firstIndex { $0.key == key }
            var track = index.map { tasteProfile.tracks[$0] } ?? TasteTrack(key: key, title: event.title.trimmingCharacters(in: .whitespacesAndNewlines), artist: event.artist.trimmingCharacters(in: .whitespacesAndNewlines), positive: event.type.isPositive, lastUpdatedMs: now)
            if track.title.isEmpty { track.title = event.title }
            if track.artist.isEmpty { track.artist = event.artist }
            track.positive = event.type.isPositive; track.lastUpdatedMs = now
            if let index { tasteProfile.tracks[index] = track } else { tasteProfile.tracks.append(track) }
        }
        tasteProfile.updatedAtMs = now
        boundProfile()
    }

    public mutating func expose(_ track: Track, inRadio: Bool, now: Int64) {
        let key = track.artist.radioArtistKey
        guard !key.isEmpty, !track.sourceId.isEmpty else { return }
        if inRadio {
            exposures.removeAll { $0.trackId == track.id }
            exposures.append(RadioExposure(track: track, now: now))
            prune(now: now)
        }
        let index = tasteProfile.artists.firstIndex { $0.key == key }
        var stat = index.map { tasteProfile.artists[$0] } ?? TasteArtist(key: key, name: track.artist.trimmingCharacters(in: .whitespacesAndNewlines))
        if stat.name.isEmpty { stat.name = track.artist }
        stat.playCount = min(999, stat.playCount + 1); stat.lastUpdatedMs = max(stat.lastUpdatedMs, now)
        if let index { tasteProfile.artists[index] = stat } else { tasteProfile.artists.append(stat) }
        tasteProfile.updatedAtMs = now
        boundProfile()
    }

    @discardableResult public mutating func undoDislike(trackId: String, now: Int64) -> Bool {
        guard let index = events.lastIndex(where: { $0.trackId == trackId && !$0.type.isPositive }) else { return false }
        let removed = events.remove(at: index)
        prune(now: now)
        if let artist = tasteProfile.artists.firstIndex(where: { $0.key == removed.artistKey }) {
            tasteProfile.artists[artist].negativeScore = max(0, tasteProfile.artists[artist].negativeScore - removed.type.weight)
            tasteProfile.artists[artist].lastUpdatedMs = max(tasteProfile.artists[artist].lastUpdatedMs, now)
            tasteProfile.updatedAtMs = now
            boundProfile()
        }
        return true
    }

    public mutating func recordSeeds(_ ids: [String]) {
        let ids = ids.map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }.orderedUnique
        recentSeedIds = Array((recentSeedIds.filter { !ids.contains($0) } + ids).suffix(9))
    }

    private mutating func prune(now: Int64) {
        events = Array(events.filter { $0.timestampMs >= now - 30 * RadioClock.dayMs && $0.timestampMs <= now }
            .enumerated().sorted { $0.element.timestampMs == $1.element.timestampMs ? $0.offset < $1.offset : $0.element.timestampMs < $1.element.timestampMs }.map(\.element).suffix(400))
        exposures = Array(exposures.filter { $0.timestampMs >= now - 14 * RadioClock.dayMs && $0.timestampMs <= now }
            .enumerated().sorted { $0.element.timestampMs == $1.element.timestampMs ? $0.offset < $1.offset : $0.element.timestampMs < $1.element.timestampMs }.map(\.element).suffix(200))
    }
    private mutating func boundProfile() {
        let eligible = tasteProfile.artists.filter { !$0.name.isEmpty }
        let negative = Array(eligible.filter { $0.netScore < 0 }.sorted { $0.lastUpdatedMs > $1.lastUpdatedMs }.prefix(20))
        let reserved = Set(negative.map(\.key))
        let other = eligible.filter { !reserved.contains($0.key) }.enumerated().sorted {
            if $0.element.netScore != $1.element.netScore { return $0.element.netScore > $1.element.netScore }
            if $0.element.lastUpdatedMs != $1.element.lastUpdatedMs { return $0.element.lastUpdatedMs > $1.element.lastUpdatedMs }
            return $0.offset < $1.offset
        }.map(\.element)
        tasteProfile.artists = negative + other.prefix(60 - negative.count)
        let recent = tasteProfile.tracks.filter { !$0.title.isEmpty }.enumerated().sorted {
            $0.element.lastUpdatedMs == $1.element.lastUpdatedMs ? $0.offset < $1.offset : $0.element.lastUpdatedMs > $1.element.lastUpdatedMs
        }.map(\.element)
        let selected = Array(recent.filter { !$0.positive }.prefix(40)) + Array(recent.filter { $0.positive }.prefix(40))
        let keys = Set(selected.map(\.key))
        tasteProfile.tracks = (selected + recent.filter { !keys.contains($0.key) }.prefix(80 - selected.count)).sorted { $0.lastUpdatedMs > $1.lastUpdatedMs }
    }
}

public struct RadioPersistence: Codable, Sendable {
    public var history = RadioHistory()
    public var isActive = false
    public var pending: [RadioRecommendation] = []
    public var savedAtMs: Int64 = 0
    public init() {}
    public func restoredSession(now: Int64) -> RadioSession? {
        guard isActive, savedAtMs > 0, now >= savedAtMs, now - savedAtMs <= 6 * 3_600_000, !pending.isEmpty else { return nil }
        var currentHistory = history
        let recent = Set(currentHistory.snapshot(now: now).recentTrackIds)
        let available = pending.filter { !recent.contains($0.track.id) }
        guard !available.isEmpty else { return nil }
        var session = RadioSession(recentSeedIds: history.recentSeedIds)
        session.queuedRecommendations = available.map { RadioRecommendation(track: $0.track.withoutStream, reason: $0.reason) }
        return session
    }
    public mutating func save(session: RadioSession?, now: Int64) {
        isActive = session != nil
        let next = session?.pending.map { RadioRecommendation(track: $0.track.withoutStream, reason: $0.reason) } ?? []
        // Save only on a recommendation change, so unrelated checkpoints cannot refresh the cache TTL.
        if pending != next { pending = next; savedAtMs = next.isEmpty ? 0 : now }
    }
}
