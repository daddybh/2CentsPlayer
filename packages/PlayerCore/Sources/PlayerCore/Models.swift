import Foundation

public enum TrackSource: String, Codable, CaseIterable, Sendable {
    case netease, kuwo
    public var label: String { self == .netease ? "网易云" : "酷我" }
}

public struct Track: Codable, Identifiable, Hashable, Sendable {
    public var id: String { "\(source.rawValue):\(sourceId)" }
    public var source: TrackSource
    public var sourceId: String
    public var title: String
    public var artist: String
    public var album: String
    public var durationMs: Int
    public var coverUrl: String
    public var audioUrl: String

    private enum CodingKeys: String, CodingKey { case id, source, sourceId, title, artist, album, durationMs, coverUrl, audioUrl }

    public init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        source = try values.decodeIfPresent(TrackSource.self, forKey: .source) ?? .netease
        let storedID = try values.decodeIfPresent(String.self, forKey: .id) ?? ""
        let explicitID = try values.decodeIfPresent(String.self, forKey: .sourceId) ?? ""
        let prefix = "\(source.rawValue):"
        sourceId = explicitID.isEmpty ? (storedID.hasPrefix(prefix) ? String(storedID.dropFirst(prefix.count)) : storedID) : explicitID
        title = try values.decode(String.self, forKey: .title)
        artist = try values.decode(String.self, forKey: .artist)
        album = try values.decodeIfPresent(String.self, forKey: .album) ?? ""
        durationMs = max(0, try values.decodeIfPresent(Int.self, forKey: .durationMs) ?? 0)
        coverUrl = try values.decodeIfPresent(String.self, forKey: .coverUrl) ?? ""
        audioUrl = try values.decodeIfPresent(String.self, forKey: .audioUrl) ?? ""
    }

    public func encode(to encoder: Encoder) throws {
        var values = encoder.container(keyedBy: CodingKeys.self)
        try values.encode(id, forKey: .id); try values.encode(source, forKey: .source)
        try values.encode(sourceId, forKey: .sourceId); try values.encode(title, forKey: .title)
        try values.encode(artist, forKey: .artist); try values.encode(album, forKey: .album)
        try values.encode(durationMs, forKey: .durationMs); try values.encode(coverUrl, forKey: .coverUrl)
        try values.encode(audioUrl, forKey: .audioUrl)
    }

    public init(source: TrackSource = .netease, sourceId: String, title: String, artist: String,
                album: String = "", durationMs: Int = 0, coverUrl: String = "", audioUrl: String = "") {
        self.source = source
        self.sourceId = sourceId
        self.title = title
        self.artist = artist
        self.album = album
        self.durationMs = max(0, durationMs)
        self.coverUrl = coverUrl
        self.audioUrl = audioUrl
    }

    public var dedupeKey: String {
        let primaryArtist = artist.components(separatedBy: CharacterSet(charactersIn: ",、/&")).first ?? artist
        return "\(title.normalizedForMatch)::\(primaryArtist.normalizedForMatch)"
    }

    /// Signed stream URLs expire. Never persist one as the source of truth.
    public var withoutStream: Track {
        var copy = self
        copy.audioUrl = ""
        return copy
    }

    /// Enrichment must never change the song's identity or replace a valid catalog duration.
    public func mergingMetadata(from other: Track) -> Track {
        var result = self
        if result.album.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { result.album = other.album }
        if result.coverUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { result.coverUrl = other.coverUrl }
        if result.durationMs <= 0 { result.durationMs = max(0, other.durationMs) }
        return result
    }

    public var needsMetadata: Bool { album.isEmpty || coverUrl.isEmpty || durationMs <= 0 }
}

extension String {
    var normalizedForMatch: String { lowercased().filter { $0.isLetter || $0.isNumber } }
    var secureURL: String { hasPrefix("http://") ? "https://" + dropFirst(7) : self }
}

public enum ChartCategory: String, CaseIterable, Sendable {
    case all = "全部", official = "官方", style = "曲风", region = "地区", global = "全球", scene = "特色"

    public static func classify(name: String, toplistType: String) -> Self {
        if !toplistType.isEmpty { return .official }
        let name = name.lowercased()
        let groups: [(Self, [String])] = [
            (.global, ["billboard", "beatport", "itunes", "oricon", "uk榜", "英国榜", "美国榜", "法国榜", "德国榜", "俄罗斯榜", "日本榜", "全球榜"]),
            (.region, ["欧美", "日语", "韩语", "俄语", "越南", "泰语", "粤语", "华语", "港台"]),
            (.style, ["说唱", "摇滚", "民谣", "电音", "电子", "古典", "acg", "国风", "游戏", "二次元", "爵士", "蓝调", "乡村", "r&b", "嘻哈"])
        ]
        return groups.first { $0.1.contains(where: name.contains) }?.0 ?? .scene
    }
}

public struct MusicChart: Identifiable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let coverUrl: String
    public let description: String
    public let updateFrequency: String
    public let trackCount: Int
    public let category: ChartCategory

    public init(id: String, name: String, coverUrl: String, description: String,
                updateFrequency: String, trackCount: Int, category: ChartCategory) {
        self.id = id; self.name = name; self.coverUrl = coverUrl; self.description = description
        self.updateFrequency = updateFrequency; self.trackCount = trackCount; self.category = category
    }
}

public struct SearchPage: Sendable {
    public var tracks: [Track]
    public var nextOffsets: [TrackSource: Int]
    public var hasMore: Set<TrackSource>
    public var warnings: [String]

    public init(tracks: [Track], nextOffsets: [TrackSource: Int], hasMore: Set<TrackSource>, warnings: [String] = []) {
        self.tracks = tracks; self.nextOffsets = nextOffsets; self.hasMore = hasMore; self.warnings = warnings
    }
}

public enum PlayerError: LocalizedError {
    case message(String)
    public var errorDescription: String? { if case let .message(text) = self { return text }; return nil }
}

public enum PlaybackQuality {
    public static func accepts(catalogMs: Int, resolvedMs: Int, isPreview: Bool) -> Bool {
        guard !isPreview else { return false }
        guard resolvedMs > 0 else { return true }
        if catalogMs <= 0 { return resolvedMs >= 60_000 }
        if catalogMs >= 60_000 && resolvedMs < 60_000 { return false }
        return catalogMs < 90_000 || Double(resolvedMs) / Double(catalogMs) >= 0.7
    }
}

public struct PlaybackQueue: Codable, Equatable, Sendable {
    public private(set) var tracks: [Track] = []
    public private(set) var index: Int = 0
    public var current: Track? { tracks.indices.contains(index) ? tracks[index] : nil }
    public var remaining: Int { max(0, tracks.count - index - 1) }
    public init() {}

    public mutating func replace(_ tracks: [Track], startingAt id: String) {
        var seen = Set<String>()
        self.tracks = tracks.filter { seen.insert($0.id).inserted }
        index = self.tracks.firstIndex { $0.id == id } ?? 0
    }
    @discardableResult public mutating func select(_ newIndex: Int) -> Bool {
        guard tracks.indices.contains(newIndex) else { return false }
        index = newIndex
        return true
    }
    public mutating func append(_ newTracks: [Track]) {
        var seen = Set(tracks.map(\.id))
        tracks += newTracks.filter { seen.insert($0.id).inserted }
    }
    public mutating func update(_ track: Track) {
        guard let index = tracks.firstIndex(where: { $0.id == track.id }) else { return }
        tracks[index] = track
    }
    public mutating func removeUpcoming(ids: Set<String>) {
        tracks = tracks.enumerated().filter { $0.offset <= index || !ids.contains($0.element.id) }.map(\.element)
    }
    public var forPersistence: PlaybackQueue {
        var copy = self
        copy.tracks = tracks.map(\.withoutStream)
        return copy
    }
}

public struct LibrarySnapshot: Codable, Sendable {
    public var version = 1
    public var favorites: [Track] = []
    public var recent: [Track] = []
    public var blockedTrackIDs: Set<String> = []
    public var queue = PlaybackQueue()
    public var position: Double = 0
    public var radio: RadioPersistence? = nil
    public init() {}
}

/// Ordered by the provider's popular-artist ranking, not catalog size.
public struct MusicArtist: Identifiable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let coverUrl: String
    public let rank: Int

    public init(id: String, name: String, coverUrl: String, rank: Int) {
        self.id = id; self.name = name; self.coverUrl = coverUrl; self.rank = rank
    }
}

/// Metadata from the selected audio track; kept separate from persisted catalog records.
public struct AudioQualityInfo: Equatable, Sendable {
    public let codec: String
    public let bitRate: Int
    public let sampleRate: Int
    public let bitDepth: Int
    public let estimatedBitRate: Bool

    public init(codec: String, bitRate: Int = 0, sampleRate: Int = 0, bitDepth: Int = 0, estimatedBitRate: Bool = false) {
        self.codec = codec
        self.bitRate = max(0, bitRate); self.sampleRate = max(0, sampleRate); self.bitDepth = max(0, bitDepth)
        self.estimatedBitRate = estimatedBitRate
    }

    public var summary: String {
        let lossless = ["FLAC", "ALAC", "PCM"].contains(codec)
        var parts: [String] = []
        if lossless { parts.append("无损") }
        else if codec == "MP3", bitRate > 0 {
            parts.append(bitRate >= 256_000 ? "高音质" : bitRate >= 160_000 ? "较高音质" : "标准音质")
        }
        parts.append(codec)
        if !lossless && bitRate > 0 { parts.append("\(estimatedBitRate ? "约 " : "")\((bitRate + 500) / 1000) kbps") }
        var resolution: [String] = []
        if lossless && bitDepth > 0 { resolution.append("\(bitDepth)-bit") }
        if sampleRate > 0 {
            let rate = sampleRate % 1000 == 0 ? String(sampleRate / 1000) : String(Double(sampleRate) / 1000)
            resolution.append("\(rate) kHz")
        }
        if !resolution.isEmpty { parts.append(resolution.joined(separator: " / ")) }
        return parts.joined(separator: " · ")
    }
}
