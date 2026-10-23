import Foundation

actor RadioHotPool {
    private let music: any MusicServing
    private let clock: @Sendable () -> Int64
    private var cached: [Track] = []
    private var cachedAt: Int64 = 0
    init(music: any MusicServing, clock: @escaping @Sendable () -> Int64) { self.music = music; self.clock = clock }
    func tracks() async throws -> [Track] {
        let now = clock()
        if !cached.isEmpty, now >= cachedAt, now - cachedAt <= 1_800_000 { return Array(cached.prefix(60)) }
        let charts = try await music.charts()
        let hot = charts.filter { chart in Self.keywords.contains { chart.name.contains($0) } }
        let selected = Array((hot.isEmpty ? charts : hot).prefix(10))
        var collected: [(Int, [Track])] = []
        // Bounded parallelism of four charts, stable chart order (not network completion order).
        for start in stride(from: 0, to: selected.count, by: 4) {
            let slice = Array(selected.enumerated().dropFirst(start).prefix(4))
            let batch = try await withThrowingTaskGroup(of: (Int, [Track]).self) { group in
                for (index, chart) in slice {
                    group.addTask {
                        do { return (index, try await self.music.radioChartTracks(id: chart.id, limit: 50)) }
                        catch { try rethrowRadioCancellation(error); return (index, []) }
                    }
                }
                var values: [(Int, [Track])] = []
                for try await value in group { values.append(value) }
                return values
            }
            collected += batch
        }
        var seen = Set<String>()
        let tracks = collected.sorted { $0.0 < $1.0 }.flatMap(\.1).filter { seen.insert($0.radioStableKey.isEmpty ? $0.id : $0.radioStableKey).inserted }
        if !tracks.isEmpty { cached = tracks; cachedAt = now }
        return Array(tracks.prefix(60))
    }
    private static let keywords = ["热歌", "飙升", "新歌", "原创", "热销", "流行", "华语", "欧美", "港台", "日韩", "说唱", "电音", "民谣", "摇滚", "古风", "ACG"]
}

actor RadioSimilarCandidates: RadioCandidateSource {
    private let music: any MusicServing
    private let clock: @Sendable () -> Int64
    private var cache: [String: (Int64, [Track])] = [:]
    private var lru: [String] = []
    init(music: any MusicServing, clock: @escaping @Sendable () -> Int64) { self.music = music; self.clock = clock }
    func candidates(settings: RecommendationSettings, apiKey: String, request: RadioRequest) async throws -> [RadioCandidate] {
        let seeds = Array(request.favoriteSeeds.filter { $0.source == .netease && !$0.sourceId.isEmpty }.prefix(3))
        let pools = try await withThrowingTaskGroup(of: (Int, [Track]).self) { group in
            for (index, seed) in seeds.enumerated() { group.addTask { (index, try await self.pool(seed)) } }
            var result: [(Int, [Track])] = []
            for try await item in group { result.append(item) }
            return result.sorted { $0.0 < $1.0 }.map(\.1)
        }
        let blocked = request.negativeTrackIds.union(request.avoidTrackIds)
        let filtered = pools.map { $0.filter { !blocked.contains($0.id) && !request.avoidTrackKeys.contains($0.radioStableKey) } }
        var order: [String] = [], merged: [String: RadioCandidate] = [:]
        for offset in 0..<(filtered.map(\.count).max() ?? 0) {
            for (index, tracks) in filtered.enumerated() where tracks.indices.contains(offset) {
                let track = tracks[offset], key = track.radioStableKey
                if var candidate = merged[key] {
                    candidate.matchedSeedIds.insert(seeds[index].id); merged[key] = candidate
                } else {
                    var candidate = RadioCandidate(title: track.title, artist: track.artist, reason: "因为你喜欢「\(seeds[index].title)」", track: track)
                    candidate.matchedSeedIds = [seeds[index].id]; candidate.retrievalSources = ["netease-simi"]
                    order.append(key); merged[key] = candidate
                }
            }
        }
        return order.prefix(request.rawCandidateLimit).compactMap { merged[$0] }
    }
    private func pool(_ seed: Track) async throws -> [Track] {
        let now = clock()
        lru.removeAll { $0 == seed.id }; lru.append(seed.id)
        if let (time, tracks) = cache[seed.id], now >= time, now - time <= (tracks.isEmpty ? 30_000 : 1_800_000) { return tracks }
        let tracks: [Track]
        do { tracks = try await music.radioSimilar(to: seed) }
        catch { try rethrowRadioCancellation(error); tracks = [] }
        cache[seed.id] = (now, tracks)
        while lru.count > 24 { cache.removeValue(forKey: lru.removeFirst()) }
        return tracks
    }
}

struct RadioPoolItem: Sendable {
    var id: String
    var track: Track
    var source: String
}

struct RadioAICandidates: RadioCandidateSource {
    let music: any MusicServing
    let transport: any HTTPTransport
    let hotPool: RadioHotPool
    let clock: @Sendable () -> Int64
    init(music: any MusicServing, transport: any HTTPTransport, clock: @escaping @Sendable () -> Int64) {
        self.music = music; self.transport = transport; self.clock = clock
        hotPool = RadioHotPool(music: music, clock: clock)
    }
    func candidates(settings: RecommendationSettings, apiKey: String, request: RadioRequest) async throws -> [RadioCandidate] {
        guard settings.isComplete(apiKey: apiKey) else { return [] }
        async let hot = loadHot()
        async let local = loadLocal(request)
        let blocked = request.negativeTrackIds.union(request.avoidTrackIds)
        let pool = try await (local + hot).filter { !blocked.contains($0.track.id) && !request.avoidTrackKeys.contains($0.track.radioStableKey) }
        let messages = RadioPrompts.messages(request: request, pool: pool, now: clock())
        var call = URLRequest(url: try settings.completionsURL())
        call.httpMethod = "POST"; call.timeoutInterval = 35
        call.setValue("application/json", forHTTPHeaderField: "Content-Type")
        call.setValue("Bearer \(apiKey.trimmed)", forHTTPHeaderField: "Authorization")
        var body: [String: Any] = ["model": settings.model.trimmed, "stream": false, "messages": messages]
        if settings.isDeepSeek { body["thinking"] = ["type": "disabled"] }
        call.httpBody = try JSONSerialization.data(withJSONObject: body)
        let data = try await transport.data(for: call)
        let content = try RadioResponseParser.content(Requests.json(data))
        return try RadioResponseParser.parse(content, pool: pool).prefix(request.rawCandidateLimit).map { $0 }
    }
    private func loadHot() async throws -> [RadioPoolItem] {
        do { return try await hotPool.tracks().enumerated().map { RadioPoolItem(id: "hot_\($0.offset + 1)", track: $0.element, source: "netease-hot") } }
        catch { try rethrowRadioCancellation(error); return [] }
    }
    private func loadLocal(_ request: RadioRequest) async throws -> [RadioPoolItem] {
        var result: [RadioPoolItem] = [], seen = Set<String>()
        for query in Self.queries(request) {
            do {
                // Android AiSearchTool caps the merged search result at eight per query.
                let tracks = try await music.radioSearch(query, limitPerSource: 8)
                for track in tracks.prefix(8) where seen.insert(track.radioStableKey.isEmpty ? track.id : track.radioStableKey).inserted {
                    result.append(RadioPoolItem(id: "cand_\(result.count + 1)", track: track, source: track.source.rawValue))
                }
            } catch { try rethrowRadioCancellation(error) }
        }
        return result
    }
    static func queries(_ request: RadioRequest) -> [String] {
        let liked = request.tasteProfile.artists.filter { !$0.name.isEmpty && $0.netScore > 0 }.enumerated().sorted {
            if $0.element.netScore != $1.element.netScore { return $0.element.netScore > $1.element.netScore }
            if $0.element.lastUpdatedMs != $1.element.lastUpdatedMs { return $0.element.lastUpdatedMs > $1.element.lastUpdatedMs }
            return $0.offset < $1.offset
        }.map { $0.element.name }
        let seedArtists = request.favoriteSeeds.map { $0.artist.components(separatedBy: CharacterSet(charactersIn: ",、/&")).first?.trimmed ?? "" }.filter { !$0.isEmpty }
        return Array((liked + seedArtists).orderedUnique.prefix(2))
    }
}
