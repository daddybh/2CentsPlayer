import Foundation

/// Pure state, persisted by the app. Limits and expiration match Android RadioHistoryStore.
public struct RadioHistory: Codable, Equatable, Sendable {
    public var events: [RadioFeedbackEvent] = []
    public var exposures: [RadioExposure] = []
    public var ordinaryExposures: [RadioExposure] = []
    public var recentSeedIds: [String] = []
    public var tasteProfile = TasteProfile()
    public var steer: RadioSteer?
    public var unplayable: [String: Int64] = [:]

    private enum CodingKeys: String, CodingKey {
        case events, exposures, ordinaryExposures, recentSeedIds, tasteProfile, steer, unplayable
    }

    public init() {}

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        events = try container.decodeIfPresent([RadioFeedbackEvent].self, forKey: .events) ?? []
        exposures = try container.decodeIfPresent([RadioExposure].self, forKey: .exposures) ?? []
        ordinaryExposures = try container.decodeIfPresent([RadioExposure].self, forKey: .ordinaryExposures) ?? []
        recentSeedIds = try container.decodeIfPresent([String].self, forKey: .recentSeedIds) ?? []
        tasteProfile = try container.decodeIfPresent(TasteProfile.self, forKey: .tasteProfile) ?? TasteProfile()
        steer = try container.decodeIfPresent(RadioSteer.self, forKey: .steer)
        unplayable = try container.decodeIfPresent([String: Int64].self, forKey: .unplayable) ?? [:]
    }

    public static let unplayableTtlMs: Int64 = 3 * 24 * 60 * 60 * 1000
    private static let maxUnplayable = 300
    private static let presetLabels = Set(RadioSteer.presets.map(\.label))

    public mutating func snapshot(now: Int64) -> RadioHistorySnapshot {
        compactMemory(now: now)
        prune(now: now)
        let effective = events.filter { $0.type != .mildNegative || $0.timestampMs >= now - 7 * RadioClock.dayMs }
        var latest: [String: RadioFeedbackEvent] = [:]
        for event in events { latest[event.trackId] = event }
        let latestEffective = latest.values.filter { $0.type != .mildNegative || $0.timestampMs >= now - 7 * RadioClock.dayMs }
        var result = RadioHistorySnapshot(evaluatedAtMs: now)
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
        let signals = effective.map { ($0.trackId, $0.artistKey, $0.timestampMs, $0.title.isEmpty ? "" : "\($0.title.normalizedForMatch)::\($0.artist.radioArtistKey.normalizedForMatch)") }
            + exposures.map { ($0.trackId, $0.artistKey, $0.timestampMs, $0.stableTrackKey) }
        let recent = signals.enumerated().sorted { $0.element.2 == $1.element.2 ? $0.offset < $1.offset : $0.element.2 > $1.element.2 }.map(\.element)
        result.recentTrackIds = recent.map { $0.0 }.orderedUnique
        result.recentArtistKeys = recent.map { $0.1 }.orderedUnique
        result.recentTrackKeys = recent.map { $0.3 }.filter { !$0.isEmpty }.orderedUnique
        result.tasteProfile = tasteProfile
        result.listeningContext = RadioListeningContextBuilder.build(
            nowMs: now,
            memory: tasteProfile.memory,
            events: events,
            exposures: exposures + ordinaryExposures,
            unplayableKeys: Set(activeUnplayable(now: now).keys),
            steer: activeSteer(now: now)
        )
        return result
    }

    public func activeSteer(now: Int64) -> RadioSteer? {
        guard let steer, steer.isActive(at: now) else { return nil }
        return steer
    }

    public mutating func saveSteer(_ next: RadioSteer?, now: Int64) {
        guard let next, !next.label.trimmed.isEmpty else {
            steer = nil
            return
        }
        steer = next
        if !next.searchQuery.trimmed.isEmpty && !Self.presetLabels.contains(next.label) {
            remember(kind: "steer", subject: next.label, timestamp: next.setAtMs, now: now)
        }
    }

    /// 音源不可用的歌曲在 3 天内不再推荐（跨音源、跨版本键），避免每轮都挑到放不了的歌。
    public mutating func recordUnplayable(_ tracks: [Track], now: Int64) {
        guard !tracks.isEmpty else { return }
        var map = activeUnplayable(now: now)
        for track in tracks {
            let key = track.radioBaseKey
            if !key.isEmpty { map[key] = now }
        }
        let bounded = map.sorted { $0.value > $1.value }.prefix(Self.maxUnplayable)
        unplayable = Dictionary(uniqueKeysWithValues: bounded.map { ($0.key, $0.value) })
    }

    private func activeUnplayable(now: Int64) -> [String: Int64] {
        unplayable.filter { _, at in now >= at && now - at <= Self.unplayableTtlMs }
    }

    public mutating func record(_ event: RadioFeedbackEvent, inRadio: Bool, now: Int64, positionMs: Int64? = nil, durationMs: Int64? = nil, observedPlayedMs: Int64? = nil) {
        let origin = inRadio ? "recommendation" : "ordinary"
        if tasteProfile.memory == nil { tasteProfile.memory = PreferenceMemory() }
        tasteProfile.memory?.record(kind: event.type.rawValue, subject: event.title, artist: event.artist, timestamp: event.timestampMs, now: now,
            positionMs: positionMs ?? event.positionMs, durationMs: durationMs ?? event.durationMs, observedPlayedMs: observedPlayedMs ?? event.observedPlayedMs, origin: origin)
        if inRadio {
            var enriched = event
            enriched.positionMs = positionMs ?? event.positionMs
            enriched.durationMs = durationMs ?? event.durationMs
            enriched.observedPlayedMs = observedPlayedMs ?? event.observedPlayedMs
            enriched.origin = origin
            events.append(enriched)
            prune(now: now)
        }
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
        if tasteProfile.memory == nil { tasteProfile.memory = PreferenceMemory() }
        tasteProfile.memory?.record(kind: "play", subject: track.title, artist: track.artist, timestamp: now, now: now, origin: inRadio ? "recommendation" : "ordinary")
        if inRadio {
            exposures.removeAll { $0.trackId == track.id }
            exposures.append(RadioExposure(track: track, now: now, source: "radio"))
            prune(now: now)
        } else {
            ordinaryExposures.append(RadioExposure(track: track, now: now, source: "ordinary"))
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
        remember(kind: "undoNegative", subject: removed.title, artist: removed.artist, timestamp: now, now: now)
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

    public mutating func remember(kind: String, subject: String, artist: String = "", timestamp: Int64, now: Int64) {
        if tasteProfile.memory == nil { tasteProfile.memory = PreferenceMemory() }
        tasteProfile.memory?.record(kind: kind, subject: subject, artist: artist, timestamp: timestamp, now: now)
    }
    private mutating func compactMemory(now: Int64) {
        if tasteProfile.memory == nil { tasteProfile.memory = PreferenceMemory() }
        if tasteProfile.memory?.backfilled != true {
            let cutoff = ((tasteProfile.memory?.today ?? []) + (tasteProfile.memory?.summaries ?? [])).map(\.firstMs).min() ?? Int64.max
            for event in events where event.timestampMs < cutoff {
                tasteProfile.memory?.record(kind: event.type.rawValue, subject: event.title, artist: event.artist, timestamp: event.timestampMs, now: now,
                    positionMs: event.positionMs, durationMs: event.durationMs, observedPlayedMs: event.observedPlayedMs, origin: event.origin == "unknown" ? "legacy" : event.origin)
            }
            for event in exposures where event.timestampMs < cutoff {
                tasteProfile.memory?.record(kind: "play", subject: event.title, artist: event.artist, timestamp: event.timestampMs, now: now, origin: "legacy")
            }
            tasteProfile.memory?.backfilled = true
        }
        tasteProfile.memory?.compact(now: now)
    }

    private mutating func prune(now: Int64) {
        events = Array(events.filter { $0.timestampMs >= now - 30 * RadioClock.dayMs && $0.timestampMs <= now }
            .enumerated().sorted { $0.element.timestampMs == $1.element.timestampMs ? $0.offset < $1.offset : $0.element.timestampMs < $1.element.timestampMs }.map(\.element).suffix(400))
        exposures = Array(exposures.filter { $0.timestampMs >= now - 14 * RadioClock.dayMs && $0.timestampMs <= now }
            .enumerated().sorted { $0.element.timestampMs == $1.element.timestampMs ? $0.offset < $1.offset : $0.element.timestampMs < $1.element.timestampMs }.map(\.element).suffix(200))
        ordinaryExposures = Array(ordinaryExposures.filter { $0.timestampMs >= now - 30 * RadioClock.dayMs && $0.timestampMs <= now }
            .enumerated().sorted { $0.element.timestampMs == $1.element.timestampMs ? $0.offset < $1.offset : $0.element.timestampMs < $1.element.timestampMs }.map(\.element).suffix(400))
        unplayable = activeUnplayable(now: now)
        if let steer, !steer.isActive(at: now) { self.steer = nil }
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
        let snapshot = currentHistory.snapshot(now: now)
        let recent = Set(snapshot.recentTrackIds)
        let blockedKeys = snapshot.listeningContext.blockedKeys
        let available = pending.filter { !recent.contains($0.track.id) && !blockedKeys.contains($0.track.radioBaseKey) }
        guard !available.isEmpty else { return nil }
        var session = RadioSession(recentSeedIds: history.recentSeedIds, startedAtMs: now)
        session.queuedRecommendations = available.map { RadioRecommendation(track: $0.track.withoutStream, reason: $0.reason) }
        if let steer = snapshot.listeningContext.steer { session.statusLabel = "按「\(steer.label)」挑选" }
        return session
    }
    public mutating func save(session: RadioSession?, now: Int64) {
        isActive = session != nil
        let next = session?.pending.map { RadioRecommendation(track: $0.track.withoutStream, reason: $0.reason) } ?? []
        // Save only on a recommendation change, so unrelated checkpoints cannot refresh the cache TTL.
        if pending != next { pending = next; savedAtMs = next.isEmpty ? 0 : now }
    }
}
