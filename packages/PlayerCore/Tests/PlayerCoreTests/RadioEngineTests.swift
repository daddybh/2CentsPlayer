import XCTest
@testable import PlayerCore

func radioTrack(_ id: String, artist: String? = nil) -> Track { Track(sourceId: id, title: "Song \(id)", artist: artist ?? "Artist \(id)", durationMs: 180_000) }

struct RadioTestMusic: MusicServing {
    var searchTracks: [Track] = []
    var similarTracks: [Track] = []
    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage { SearchPage(tracks: searchTracks, nextOffsets: [:], hasMore: []) }
    func charts() async throws -> [MusicChart] { [] }
    func chartTracks(id: String) async throws -> [Track] { [] }
    func resolve(_ track: Track) async throws -> Track { XCTFail("Radio generation must not resolve audio eagerly"); return track }
    func lyrics(_ track: Track) async throws -> String { "" }
    func similar(to track: Track) async throws -> [Track] { similarTracks }
}

actor RecordingRadioSource: RadioCandidateSource {
    private(set) var requests: [RadioRequest] = []
    var batches: [[RadioCandidate]]
    init(_ batches: [[RadioCandidate]]) { self.batches = batches }
    func candidates(settings: RecommendationSettings, apiKey: String, request: RadioRequest) async throws -> [RadioCandidate] {
        requests.append(request)
        return batches.isEmpty ? [] : batches.removeFirst()
    }
}

final class RadioEngineTests: XCTestCase {
    private let favorite = radioTrack("seed")
    private func candidates(_ prefix: String, count: Int) -> [RadioCandidate] {
        (0..<count).map { let track = radioTrack("\(prefix)\($0)"); return RadioCandidate(title: track.title, artist: track.artist, track: track) }
    }
    func testAIFirstFastStartLimitsAndNoEagerPlaybackResolution() async throws {
        let ai = RecordingRadioSource([candidates("ai", count: 2)])
        let fast = RecordingRadioSource([])
        let engine = RadioService(music: RadioTestMusic(), ai: ai, fast: fast)
        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "test", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession(), minimum: 1, fastStart: true)
        XCTAssertEqual(result.appended.count, 2); XCTAssertEqual(result.aiRequests, 1); XCTAssertEqual(result.attempts, 1)
        let requests = await ai.requests
        XCTAssertEqual(requests.first?.rawCandidateLimit, 4)
        XCTAssertEqual(requests.first?.waveTargets, RadioWaveTargets(safe: 1, adjacent: 1, surprise: 0))
        let fastCount = await fast.requests.count
        XCTAssertEqual(fastCount, 0)
    }
    func testLowYieldTriesSimilarityTwiceAndNeverCallsAITwice() async throws {
        let ai = RecordingRadioSource([[]]), fast = RecordingRadioSource([[], candidates("fallback", count: 7)])
        let engine = RadioService(music: RadioTestMusic(), ai: ai, fast: fast)
        let result = try await engine.replenish(settings: RecommendationSettings(), apiKey: "test", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())
        XCTAssertEqual(result.attempts, 3); XCTAssertEqual(result.aiRequests, 1)
        XCTAssertEqual(result.appended.count, 4); XCTAssertEqual(result.updatedSession.boundaryState, .recovering)
        let requests = await fast.requests
        XCTAssertEqual(requests.map(\.waveTargets), [RadioBoundary.recovering.targets, RadioBoundary.recovering.targets])
    }
    func testNoKeyNeverCallsAIAndCapsBatchAtSix() async throws {
        let ai = RecordingRadioSource([]), fast = RecordingRadioSource([candidates("fast", count: 12)])
        let result = try await RadioService(music: RadioTestMusic(), ai: ai, fast: fast).replenish(settings: RecommendationSettings(), apiKey: "", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())
        XCTAssertEqual(result.appended.count, 6); XCTAssertEqual(result.aiRequests, 0)
        let aiCount = await ai.requests.count
        XCTAssertEqual(aiCount, 0)
    }
    func testCancellationPropagatesWithoutFallback() async {
        struct Cancelled: RadioCandidateSource {
            func candidates(settings: RecommendationSettings, apiKey: String, request: RadioRequest) async throws -> [RadioCandidate] { throw CancellationError() }
        }
        let task = Task {
            try Task.checkCancellation()
            return try await RadioService(music: RadioTestMusic(), ai: Cancelled(), fast: Cancelled()).replenish(settings: RecommendationSettings(), apiKey: "key", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())
        }
        task.cancel()
        do { _ = try await task.value; XCTFail("Expected cancellation") } catch { XCTAssertTrue(error is CancellationError) }
        let fast = RecordingRadioSource([])
        do {
            _ = try await RadioService(music: RadioTestMusic(), ai: Cancelled(), fast: fast).replenish(settings: RecommendationSettings(), apiKey: "key", favorites: [favorite], history: RadioHistorySnapshot(), session: RadioSession())
            XCTFail("A cancellation from a source must propagate even before the parent Task flag changes")
        } catch { XCTAssertTrue(error is CancellationError) }
        let fallbackCount = await fast.requests.count
        XCTAssertEqual(fallbackCount, 0)
    }
    func testCandidateParserRejectsInventedIDsAndSupportsChunkedContent() throws {
        let track = radioTrack("real")
        let root: [String: Any] = ["choices": [["message": ["content": [["text": ["value": "```json\n"]], ["text": #"{"recommendations":[{"candidateId":"fake"},{"candidateId":"cand_1","bucket":"adjacent","reason":"因为"}]}"#], "\n```"]]]]]
        let content = try RadioResponseParser.content(root)
        let candidates = try RadioResponseParser.parse(content, pool: [RadioPoolItem(id: "cand_1", track: track, source: "netease")])
        XCTAssertEqual(candidates.count, 1); XCTAssertEqual(candidates.first?.resolvedTrack?.id, track.id); XCTAssertEqual(candidates.first?.bucket, .adjacent)
        let direct = try RadioResponseParser.parse(#"{"songs":[{"title":"One","artist":"A"},{"title":"One","artist":"A"},{"title":"","artist":"B"}]}"#, pool: [])
        XCTAssertEqual(direct.count, 1)
    }
    func testAIPoolRequestCarriesTasteAndDeepSeekOptions() async throws {
        let track = radioTrack("candidate")
        let transport = StubTransport { _ in Data(#"{"choices":[{"message":{"content":"{\"recommendations\":[{\"candidateId\":\"cand_1\",\"reason\":\"熟悉的旋律\",\"bucket\":\"safe\"}]}"}}]}"#.utf8) }
        let source = RadioAICandidates(music: RadioTestMusic(searchTracks: [track]), transport: transport, clock: { 2_000_000_000_000 })
        var history = RadioHistory()
        history.record(RadioFeedbackEvent(track: favorite, type: .strongPositive, now: 2_000_000_000_000), inRadio: false, now: 2_000_000_000_000)
        let request = RadioRules.plan(favorites: [favorite], history: history.snapshot(now: 2_000_000_000_000), session: RadioSession())
        let selected = try await source.candidates(settings: RecommendationSettings(), apiKey: "test-key", request: request)
        XCTAssertEqual(selected.first?.resolvedTrack?.id, track.id)
        let calls = await transport.requests
        let call = try XCTUnwrap(calls.first)
        let body = try Requests.json(XCTUnwrap(call.httpBody))
        XCTAssertEqual(body.object("thinking").string("type"), "disabled")
        XCTAssertTrue(body.objects("messages")[1].string("content").contains("【长期口味画像】"))
        XCTAssertTrue(body.objects("messages")[1].string("content").contains("偏爱的歌手"))
        XCTAssertEqual(call.value(forHTTPHeaderField: "Authorization"), "Bearer test-key")
    }
}
