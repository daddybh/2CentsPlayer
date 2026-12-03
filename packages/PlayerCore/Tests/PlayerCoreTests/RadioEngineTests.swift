import XCTest
@testable import PlayerCore

func radioTrack(_ id: String, artist: String? = nil) -> Track {
    Track(sourceId: id, title: "Song \(id)", artist: artist ?? "Artist \(id)", durationMs: 180_000)
}

struct RadioTestMusic: MusicServing {
    var searchTracks: [Track] = []
    var similarTracks: [Track] = []
    var artistMap: [String: [Track]] = [:]
    var matchedTracks: [String: Track] = [:]

    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage {
        SearchPage(tracks: searchTracks, nextOffsets: [:], hasMore: [])
    }
    func searchArtists(_ keyword: String) async throws -> [MusicArtist] {
        artistMap[keyword] != nil ? [MusicArtist(id: keyword, name: keyword, coverUrl: "", rank: 1)] : []
    }
    func artistTracks(id: String) async throws -> [Track] { artistMap[id] ?? [] }
    func charts() async throws -> [MusicChart] { [] }
    func chartTracks(id: String) async throws -> [Track] { [] }
    func resolve(_ track: Track) async throws -> Track {
        XCTFail("Radio generation must not resolve audio eagerly")
        return track
    }
    func lyrics(_ track: Track) async throws -> String { "" }
    func similar(to track: Track) async throws -> [Track] { similarTracks }
    func radioMatch(title: String, artist: String) async throws -> Track? { matchedTracks[title] }
}

actor FakeDj: RadioDj {
    private(set) var calls = 0
    private let handler: @Sendable (String, String) throws -> RadioDjResult

    init(_ handler: @escaping @Sendable (String, String) throws -> RadioDjResult) {
        self.handler = handler
    }

    func pick(settings: RecommendationSettings, apiKey: String, systemPrompt: String, userPrompt: String) async throws -> RadioDjResult {
        calls += 1
        return try handler(systemPrompt, userPrompt)
    }
}

final class RadioEngineTests: XCTestCase {
    private let favorite = Track(sourceId: "fav", title: "fav", artist: "Seed Artist", durationMs: 180_000)

    func testModelPicksDefineOrderAndIntentBecomesStatus() async throws {
        let pool = ["a1": "Artist A", "b1": "Artist B", "c1": "Artist C", "d1": "Artist D", "e1": "Artist E", "f1": "Artist F"]
            .sorted { $0.key < $1.key }
            .map { Track(sourceId: $0.key, title: $0.key, artist: $0.value, durationMs: 200_000) }
        let dj = FakeDj { _, user in
            let regex = try NSRegularExpression(pattern: #"(?m)^c(\d+) ([^ ]+) -"#)
            let range = NSRange(user.startIndex..., in: user)
            var ids: [String: String] = [:]
            for match in regex.matches(in: user, range: range) {
                let num = String(user[Range(match.range(at: 1), in: user)!])
                let title = String(user[Range(match.range(at: 2), in: user)!])
                ids[title] = num
            }
            return RadioDjResult(
                intent: "雨夜慢歌",
                picks: ["f1", "e1", "d1", "c1", "b1"].map { RadioDjPick(candidateId: "c\(ids[$0]!)", reason: "理由\($0)") }
            )
        }
        let music = RadioTestMusic(similarTracks: pool)
        let engine = RadioService(music: music, retriever: RadioCandidateRetriever(music: music), dj: dj)

        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "k", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())

        XCTAssertEqual(result.appended.map(\.track.title), ["f1", "e1", "d1", "c1", "b1"])
        XCTAssertEqual(result.appended.first?.reason, "理由f1")
        XCTAssertEqual(result.updatedSession.statusLabel, "雨夜慢歌")
        XCTAssertEqual(result.updatedSession.intentLabel, "雨夜慢歌")
        let calls = await dj.calls
        XCTAssertEqual(calls, 1)
    }

    func testModelFailureFallsBackToLocalRanking() async throws {
        let pool = (1...6).map { Track(sourceId: "t\($0)", title: "t\($0)", artist: "Artist \($0)", durationMs: 200_000) }
        let dj = FakeDj { _, _ in throw PlayerError.message("timeout") }
        let music = RadioTestMusic(similarTracks: pool)
        let engine = RadioService(music: music, retriever: RadioCandidateRetriever(music: music), dj: dj)

        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "k", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())

        XCTAssertEqual(result.appended.count, RadioService.batchSize)
    }

    func testFastStartSkipsModelAndReturnsTwoTracksWithoutEagerAudioResolution() async throws {
        let pool = (1...6).map { Track(sourceId: "t\($0)", title: "t\($0)", artist: "Artist \($0)", durationMs: 200_000) }
        let dj = FakeDj { _, _ in RadioDjResult(intent: "x", picks: []) }
        let music = RadioTestMusic(similarTracks: pool)
        let engine = RadioService(music: music, retriever: RadioCandidateRetriever(music: music), dj: dj)

        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "k", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession(), minimum: 1, fastStart: true)

        let calls = await dj.calls
        XCTAssertEqual(calls, 0)
        XCTAssertEqual(result.aiRequests, 0)
        XCTAssertEqual(result.appended.count, RadioService.startBatch)
    }

    func testNoKeyNeverCallsAIAndUsesLocalRanking() async throws {
        let pool = (1...8).map { Track(sourceId: "fast\($0)", title: "fast\($0)", artist: "Artist \($0)", durationMs: 200_000) }
        let dj = FakeDj { _, _ in RadioDjResult(intent: "x", picks: []) }
        let music = RadioTestMusic(similarTracks: pool)
        let engine = RadioService(music: music, retriever: RadioCandidateRetriever(music: music), dj: dj)

        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())

        let calls = await dj.calls
        XCTAssertEqual(calls, 0)
        XCTAssertEqual(result.aiRequests, 0)
        XCTAssertEqual(result.appended.count, RadioService.batchSize)
    }

    func testRecentlyHeardSkippedAndRejectedArtistsNeverReturn() async throws {
        let heard = Track(sourceId: "heard", title: "heard", artist: "Artist H", durationMs: 200_000)
        let skipped = Track(sourceId: "skipped", title: "skipped", artist: "Artist S", durationMs: 200_000)
        let rejected = Track(sourceId: "rejected", title: "rejected", artist: "Artist R", durationMs: 200_000)
        let fresh = (1...4).map { Track(sourceId: "fresh\($0)", title: "fresh\($0)", artist: "Fresh \($0)", durationMs: 200_000) }
        let context = RadioListeningContext(
            coldArtistKeys: ["artist r"],
            heardRecentlyKeys: [heard.radioBaseKey],
            suppressedKeys: [skipped.radioBaseKey]
        )
        let dj = FakeDj { _, user in
            XCTAssertFalse(user.contains("heard"))
            XCTAssertFalse(user.contains("skipped"))
            XCTAssertFalse(user.contains("rejected"))
            return RadioDjResult(intent: "x", picks: [RadioDjPick(title: "heard", artist: "Artist H"), RadioDjPick(candidateId: "c1")])
        }
        let music = RadioTestMusic(similarTracks: [heard, skipped, rejected] + fresh, matchedTracks: ["heard": heard])
        let engine = RadioService(music: music, retriever: RadioCandidateRetriever(music: music), dj: dj)

        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "k", favorites: [favorite], history: RadioHistorySnapshot(listeningContext: context), session: RadioSession())

        let titles = result.appended.map(\.track.title)
        XCTAssertTrue(titles.allSatisfy { !["heard", "skipped", "rejected"].contains($0) })
        XCTAssertFalse(titles.isEmpty)
    }

    func testOutOfPoolPickMustMatchRequestedSong() async throws {
        let pool = (1...3).map { Track(sourceId: "p\($0)", title: "p\($0)", artist: "Pool \($0)", durationMs: 200_000) }
        let dj = FakeDj { _, _ in
            RadioDjResult(intent: "x", picks: [
                RadioDjPick(title: "Real Song", artist: "Real Artist"),
                RadioDjPick(title: "Made Up", artist: "Nobody")
            ])
        }
        let matched = [
            "Real Song": Track(sourceId: "real", title: "Real Song", artist: "Real Artist", durationMs: 200_000),
            "Made Up": Track(sourceId: "wrong", title: "Completely Different", artist: "Someone Else", durationMs: 200_000)
        ]
        let music = RadioTestMusic(similarTracks: pool, matchedTracks: matched)
        let engine = RadioService(music: music, retriever: RadioCandidateRetriever(music: music), dj: dj)

        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "k", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())

        let titles = result.appended.map(\.track.title)
        XCTAssertEqual(titles.first, "Real Song")
        XCTAssertFalse(titles.contains("Completely Different"))
    }

    func testComposeKeepsAtMostTwoPerArtistAndAvoidsAdjacency() {
        let ranker = RadioCandidateRanker()
        let ordered = [("a1", "A"), ("a2", "A"), ("a3", "A"), ("b1", "B"), ("c1", "C")].map {
            RadioRetrievedCandidate(track: Track(sourceId: $0.0, title: $0.0, artist: $0.1, durationMs: 200_000), sources: [RadioSources.similar])
        }
        let batch = ranker.compose(ordered, existingQueue: [], maxCount: 5).map(\.track.title)
        XCTAssertEqual(batch, ["a1", "b1", "a2", "c1"])
    }

    func testCancellationPropagatesWithoutFallback() async {
        struct CancelledDj: RadioDj {
            func pick(settings: RecommendationSettings, apiKey: String, systemPrompt: String, userPrompt: String) async throws -> RadioDjResult {
                throw CancellationError()
            }
        }
        let pool = [Track(sourceId: "t1", title: "t1", artist: "A", durationMs: 200_000)]
        let music = RadioTestMusic(similarTracks: pool)
        let engine = RadioService(music: music, retriever: RadioCandidateRetriever(music: music), dj: CancelledDj())
        do {
            _ = try await engine.replenish(settings: RecommendationSettings(), apiKey: "key", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())
            XCTFail("Expected cancellation")
        } catch {
            XCTAssertTrue(error is CancellationError)
        }
    }

    func testRadioDjHttpOptionsAndAuditRedaction() async throws {
        let transport = StubTransport { _ in
            Data(#"{"choices":[{"message":{"content":"{\"intent\":\"轻快午后\",\"picks\":[{\"id\":\"c1\",\"r\":\"熟悉旋律\"}]}"}}]}"#.utf8)
        }
        let source = RadioAICandidates(music: RadioTestMusic(), transport: transport, clock: { 2_000_000_000_000 })
        let result = try await source.pick(settings: RecommendationSettings(), apiKey: "secret-key", systemPrompt: "sys", userPrompt: "usr")
        XCTAssertEqual(result.intent, "轻快午后")
        XCTAssertEqual(result.picks.first?.candidateId, "c1")
        let calls = await transport.requests
        let call = try XCTUnwrap(calls.first)
        let body = try Requests.json(XCTUnwrap(call.httpBody))
        XCTAssertEqual(body.object("thinking").string("type"), "disabled")
        XCTAssertEqual(body.object("response_format").string("type"), "json_object")
        XCTAssertEqual(call.value(forHTTPHeaderField: "Authorization"), "Bearer secret-key")
    }
}
