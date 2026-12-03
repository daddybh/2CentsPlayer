import Foundation

/// v3 检索：围绕「此刻」并行召回，而不是只围绕长期常听歌手。
public struct RadioCandidateRetriever: Sendable {
    public static let sourceTimeoutMs: Int64 = 6_000
    private static let rotationMs: Int64 = 15 * 60 * 1000

    private let music: any MusicServing
    private let similarSource: any RadioCandidateSource
    private let hotPool: RadioHotPool
    private let diagnostic: @Sendable (String) -> Void
    private let sourceTimeoutMs: Int64

    public init(
        music: any MusicServing,
        similarSource: (any RadioCandidateSource)? = nil,
        clock: @escaping @Sendable () -> Int64 = { RadioClock.nowMs },
        sourceTimeoutMs: Int64 = RadioCandidateRetriever.sourceTimeoutMs,
        diagnostic: @escaping @Sendable (String) -> Void = { _ in }
    ) {
        self.init(music: music, similarSource: similarSource, hotPool: nil, clock: clock, sourceTimeoutMs: sourceTimeoutMs, diagnostic: diagnostic)
    }

    init(
        music: any MusicServing,
        similarSource: (any RadioCandidateSource)? = nil,
        hotPool: RadioHotPool?,
        clock: @escaping @Sendable () -> Int64 = { RadioClock.nowMs },
        sourceTimeoutMs: Int64 = RadioCandidateRetriever.sourceTimeoutMs,
        diagnostic: @escaping @Sendable (String) -> Void = { _ in }
    ) {
        self.music = music
        self.similarSource = similarSource ?? RadioSimilarCandidates(music: music, clock: clock)
        self.hotPool = hotPool ?? RadioHotPool(music: music, clock: clock)
        self.sourceTimeoutMs = sourceTimeoutMs
        self.diagnostic = diagnostic
    }

    public func retrieve(settings: RecommendationSettings, apiKey: String, request: RadioRequest) async throws -> [RadioRetrievedCandidate] {
        try Task.checkCancellation()
        let context = request.context
        let steerQuery = context.steer?.searchQuery ?? ""
        let rejected = request.rejectedArtistKeys

        let hotArtistNames = Array(context.hotArtistKeys
            .filter { !rejected.contains($0) }
            .compactMap { key in
                context.recentCompletions.first(where: { $0.artistKey == key })?.artist.primaryArtistName
            }.prefix(2))

        let searchQueries = Array(context.recentSearches
            .filter { $0.caseInsensitiveCompare(steerQuery) != .orderedSame }
            .prefix(1))

        let excludedNames = Set(hotArtistNames.map { $0.lowercased() }).union(rejected)
        let likedArtists = likedArtistNames(request: request, exclude: excludedNames)

        typealias Job = @Sendable () async throws -> (Int, String, [RadioRetrievedCandidate], Int64)
        var jobs: [Job] = []
        var orderIndex = 0
        func addJob(_ name: String, _ block: @escaping @Sendable () async throws -> [RadioRetrievedCandidate]) {
            let idx = orderIndex
            orderIndex += 1
            let timeout = sourceTimeoutMs
            jobs.append {
                let start = RadioClock.nowMs
                let items = try await Self.runWithTimeout(ms: timeout, block: block).map { item -> RadioRetrievedCandidate in
                    var copy = item
                    copy.sources = [name]
                    return copy
                }
                return (idx, name, items, RadioClock.nowMs - start)
            }
        }

        if !steerQuery.trimmed.isEmpty {
            addJob(RadioSources.steer) { try await self.search(steerQuery, limit: 24) }
        }
        if !request.similarSeeds.isEmpty {
            addJob(RadioSources.similar) { try await self.similar(settings: settings, apiKey: apiKey, request: request) }
        }
        for name in hotArtistNames {
            addJob(RadioSources.sessionArtist) { try await self.artistTracks(name, limit: 12) }
        }
        for query in searchQueries {
            addJob(RadioSources.search) {
                async let searched = self.search(query, limit: 12)
                async let artistItems = self.artistTracks(query, limit: 10)
                return try await searched + artistItems
            }
        }
        for name in likedArtists {
            addJob(RadioSources.likedArtist) { try await self.artistTracks(name, limit: 10) }
        }
        let hotLimit = steerQuery.trimmed.isEmpty ? 24 : 8
        addJob(RadioSources.hot) { try await self.hot(limit: hotLimit) }

        let collected = try await withThrowingTaskGroup(of: (Int, String, [RadioRetrievedCandidate], Int64).self) { group in
            for job in jobs { group.addTask { try await job() } }
            var results: [(Int, String, [RadioRetrievedCandidate], Int64)] = []
            for try await item in group { results.append(item) }
            return results.sorted { $0.0 < $1.0 }
        }
        for (_, name, items, ms) in collected {
            diagnostic("  [召回] \(name): \(items.count) 首 (\(ms)ms)")
        }
        return collected.flatMap(\.2)
    }

    private static func runWithTimeout(ms: Int64, block: @escaping @Sendable () async throws -> [RadioRetrievedCandidate]) async throws -> [RadioRetrievedCandidate] {
        try Task.checkCancellation()
        return try await withThrowingTaskGroup(of: [RadioRetrievedCandidate]?.self) { group in
            group.addTask {
                do { return try await block() }
                catch is CancellationError { throw CancellationError() }
                catch { return [] }
            }
            group.addTask {
                try await Task.sleep(nanoseconds: UInt64(max(1, ms)) * 1_000_000)
                return nil
            }
            while let next = try await group.next() {
                if let items = next {
                    group.cancelAll()
                    return items
                } else {
                    group.cancelAll()
                    return []
                }
            }
            return []
        }
    }

    private func search(_ query: String, limit: Int) async throws -> [RadioRetrievedCandidate] {
        let tracks = try await music.radioSearch(query, limitPerSource: limit)
        return Array(tracks.prefix(limit)).enumerated().map { index, track in
            RadioRetrievedCandidate(track: track, sources: [], retrievalRank: index)
        }
    }

    private func artistTracks(_ name: String, limit: Int) async throws -> [RadioRetrievedCandidate] {
        guard let artist = try await music.searchArtists(name).first(where: { $0.name.caseInsensitiveCompare(name) == .orderedSame }) else {
            return []
        }
        let tracks = try await music.artistTracks(id: artist.id)
        return Array(tracks.prefix(limit)).enumerated().map { index, track in
            RadioRetrievedCandidate(track: track, sources: [], retrievalRank: index)
        }
    }

    private func hot(limit: Int) async throws -> [RadioRetrievedCandidate] {
        let tracks = try await hotPool.tracks()
        return Array(tracks.prefix(limit)).enumerated().map { index, track in
            RadioRetrievedCandidate(track: track, sources: [], retrievalRank: index)
        }
    }

    private func similar(settings: RecommendationSettings, apiKey: String, request: RadioRequest) async throws -> [RadioRetrievedCandidate] {
        let seedsById = Dictionary(request.similarSeeds.map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        var simRequest = request
        simRequest.favoriteSeeds = request.similarSeeds
        simRequest.rawCandidateLimit = 36
        let suggestions = try await similarSource.candidates(settings: settings, apiKey: apiKey, request: simRequest)
        return suggestions.enumerated().compactMap { index, suggestion in
            guard let track = suggestion.resolvedTrack else { return nil }
            let seedTitle = suggestion.matchedSeedIds.sorted().compactMap { seedsById[$0]?.title }.first ?? ""
            return RadioRetrievedCandidate(track: track, sources: [], seedTitle: seedTitle, retrievalRank: index)
        }
    }

    private func likedArtistNames(request: RadioRequest, exclude: Set<String>) -> [String] {
        let fromProfile = request.tasteProfile.artists
            .filter { !$0.name.trimmed.isEmpty && $0.netScore > 0 }
            .sorted { $0.netScore == $1.netScore ? $0.lastUpdatedMs > $1.lastUpdatedMs : $0.netScore > $1.netScore }
            .map { $0.name.primaryArtistName }
            .filter { !$0.isEmpty && !exclude.contains($0.lowercased()) }
            .orderedUnique
        let pool = Array(fromProfile.prefix(12))
        let effectivePool = pool.isEmpty
            ? request.favoriteSample.map { $0.artist.primaryArtistName }.filter { !$0.isEmpty && !exclude.contains($0.lowercased()) }.orderedUnique
            : pool
        guard !effectivePool.isEmpty else { return [] }
        let offset = Int((max(0, request.nowMs) / Self.rotationMs) % Int64(effectivePool.count))
        let rotated = Array(effectivePool.dropFirst(offset)) + Array(effectivePool.prefix(offset))
        return Array(rotated.prefix(2))
    }
}

private extension String {
    var primaryArtistName: String {
        (components(separatedBy: CharacterSet(charactersIn: ",、/&，")).first ?? "").trimmed
    }
}
