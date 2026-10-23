import Foundation

public enum RadioFeedbackType: String, Codable, Sendable {
    case strongPositive = "STRONG_POSITIVE", positive = "POSITIVE", mildNegative = "MILD_NEGATIVE"
    case strongNegative = "STRONG_NEGATIVE", replayPositive = "REPLAY_POSITIVE"
    public var isPositive: Bool { self == .positive || self == .strongPositive || self == .replayPositive }
    public var weight: Int { self == .positive || self == .mildNegative ? 1 : 2 }
}

public enum RadioBoundary: String, Codable, Sendable {
    case balanced = "BALANCED", expanding = "EXPANDING", recovering = "RECOVERING"
    public var label: String {
        switch self { case .balanced: return "探索中"; case .expanding: return "正在扩圈"; case .recovering: return "回到熟悉区" }
    }
    public var targets: RadioWaveTargets {
        switch self {
        case .balanced: return RadioWaveTargets(safe: 4, adjacent: 2, surprise: 1)
        case .expanding: return RadioWaveTargets(safe: 3, adjacent: 3, surprise: 1)
        case .recovering: return RadioWaveTargets(safe: 5, adjacent: 1, surprise: 0)
        }
    }
}

public enum RadioBucket: String, Codable, Sendable { case safe, adjacent, surprise }

public struct RadioWaveTargets: Codable, Equatable, Sendable {
    public var safe: Int
    public var adjacent: Int
    public var surprise: Int
    public init(safe: Int, adjacent: Int, surprise: Int) { self.safe = safe; self.adjacent = adjacent; self.surprise = surprise }
}

public struct RadioFeedbackEvent: Codable, Equatable, Sendable {
    public var trackId: String
    public var artistKey: String
    public var type: RadioFeedbackType
    public var timestampMs: Int64
    public var title: String
    public var artist: String
    public init(trackId: String, artistKey: String, type: RadioFeedbackType, timestampMs: Int64, title: String = "", artist: String = "") {
        self.trackId = trackId; self.artistKey = artistKey; self.type = type; self.timestampMs = timestampMs
        self.title = title; self.artist = artist
    }
    public init(track: Track, type: RadioFeedbackType, now: Int64) {
        self.init(trackId: track.id, artistKey: track.artist.radioArtistKey, type: type, timestampMs: now, title: track.title, artist: track.artist)
    }
}

public struct RadioExposure: Codable, Equatable, Sendable {
    public var trackId: String
    public var artistKey: String
    public var timestampMs: Int64
    public var stableTrackKey: String
    public var title: String
    public var artist: String
    public init(track: Track, now: Int64) {
        trackId = track.id; artistKey = track.artist.radioArtistKey; timestampMs = now
        stableTrackKey = track.radioStableKey; title = track.title; artist = track.artist
    }
}

public struct TasteArtist: Codable, Equatable, Sendable {
    public var key: String
    public var name: String
    public var positiveScore = 0
    public var negativeScore = 0
    public var playCount = 0
    public var lastUpdatedMs: Int64 = 0
    public init(key: String, name: String) { self.key = key; self.name = name }
    public var netScore: Int { positiveScore - negativeScore }
}

public struct TasteTrack: Codable, Equatable, Sendable {
    public var key: String
    public var title: String
    public var artist: String
    public var positive: Bool
    public var lastUpdatedMs: Int64
}

public struct TasteProfile: Codable, Equatable, Sendable {
    public var artists: [TasteArtist] = []
    public var tracks: [TasteTrack] = []
    public var updatedAtMs: Int64 = 0
    public init() {}
}

public struct RadioHistorySnapshot: Sendable {
    public var events: [RadioFeedbackEvent] = []
    public var positiveTrackIds: Set<String> = []
    public var negativeTrackIds: Set<String> = []
    public var positiveArtistKeys: Set<String> = []
    public var negativeArtistKeys: Set<String> = []
    public var recentTrackIds: [String] = []
    public var recentTrackKeys: [String] = []
    public var recentArtistKeys: [String] = []
    public var tasteProfile = TasteProfile()
    public init() {}
}

public struct RadioRecommendation: Codable, Equatable, Sendable {
    public var track: Track
    public var reason: String
    public init(track: Track, reason: String = "") { self.track = track; self.reason = reason }
}

public struct RadioCandidate: Sendable {
    public var title: String
    public var artist: String
    public var reason: String
    public var bucket: RadioBucket
    public var resolvedTrack: Track?
    public var matchedSeedIds: Set<String> = []
    public var retrievalSources: Set<String> = []
    public init(title: String, artist: String, reason: String = "", bucket: RadioBucket = .safe, track: Track? = nil) {
        self.title = title; self.artist = artist; self.reason = reason; self.bucket = bucket; resolvedTrack = track
    }
}

public struct RadioResolvedCandidate: Sendable {
    public var recommendation: RadioRecommendation
    public var bucket: RadioBucket
    public var matchedSeedIds: Set<String> = []
    public var retrievalSources: Set<String> = []
    public var score = 0
    public var stableKey = ""
    public var sourceRank = Int.max
    public init(track: Track, reason: String = "", bucket: RadioBucket = .safe) {
        recommendation = RadioRecommendation(track: track, reason: reason); self.bucket = bucket
    }
}

public struct RadioSession: Codable, Sendable {
    public var sessionId: String
    public var queuedRecommendations: [RadioRecommendation] = []
    public var playedTrackIds: Set<String> = []
    public var skippedTrackIds: Set<String> = []
    public var unavailableTrackIds: Set<String> = []
    public var favoritedTrackIds: Set<String> = []
    public var boundaryState: RadioBoundary = .balanced
    public var statusLabel = "探索中"
    public var isLoadingMore = false
    public var lastAutoAppendRemainingCount = -1
    public var nextAutoRetryAtMs: Int64 = 0
    public var consecutiveLowYieldCount = 0
    public var usedSeedIds: [String] = []
    public var recentSeedIds: [String] = []
    public init(sessionId: String = UUID().uuidString, recentSeedIds: [String] = []) {
        self.sessionId = sessionId; self.recentSeedIds = recentSeedIds; usedSeedIds = recentSeedIds
    }
    public var excludedIds: Set<String> { playedTrackIds.union(skippedTrackIds).union(unavailableTrackIds) }
    public func remaining(currentId: String?) -> Int {
        guard let index = queuedRecommendations.firstIndex(where: { $0.track.id == currentId }) else { return pending.count }
        return queuedRecommendations[index...].filter { !excludedIds.contains($0.track.id) }.count
    }
    public var pending: [RadioRecommendation] { queuedRecommendations.filter { !excludedIds.contains($0.track.id) } }
}

public struct RadioRequest: Sendable {
    public var boundaryState: RadioBoundary
    public var waveTargets: RadioWaveTargets
    public var rawCandidateLimit = 12
    public var favoriteSeeds: [Track]
    public var positiveTrackIds: Set<String>
    public var negativeTrackIds: Set<String>
    public var avoidTrackIds: Set<String>
    public var avoidArtistKeys: Set<String>
    public var positiveArtistKeys: Set<String>
    public var negativeArtistKeys: Set<String>
    public var avoidTrackKeys: Set<String>
    public var tasteProfile: TasteProfile
}

public enum RadioFeedback {
    public static func skip(positionMs: Int, durationMs: Int) -> RadioFeedbackType {
        positionMs <= 30_000 || (durationMs > 0 && Double(max(0, positionMs)) / Double(durationMs) <= 0.25) ? .strongNegative : .mildNegative
    }
    public static func completion(positionMs: Int, durationMs: Int) -> RadioFeedbackType? {
        positionMs >= 120_000 || (durationMs >= 90_000 && Double(max(0, positionMs)) / Double(durationMs) >= 0.70) ? .positive : nil
    }
}

public enum RadioClock {
    public static var nowMs: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    public static let dayMs: Int64 = 86_400_000
}

extension String {
    public var radioArtistKey: String {
        (components(separatedBy: CharacterSet(charactersIn: ",、/&")).first ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }
}
extension Track {
    public var radioStableKey: String { title.normalizedForMatch.isEmpty ? "" : "\(title.normalizedForMatch)::\(artist.radioArtistKey.normalizedForMatch)" }
    // Android's scorer/composer intentionally preserve punctuation in the primary artist key.
    var radioQueueKey: String { "\(title.normalizedForMatch)::\(artist.radioArtistKey)" }
}
extension Array where Element: Hashable {
    var orderedUnique: [Element] { var seen = Set<Element>(); return filter { seen.insert($0).inserted } }
}
