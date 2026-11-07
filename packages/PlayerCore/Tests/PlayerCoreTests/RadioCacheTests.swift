import XCTest
@testable import PlayerCore

actor RadioCatalogSpy: MusicServing {
    private(set) var chartRequests: [(String, Int)] = []
    private(set) var similarRequests: [String] = []
    private(set) var simultaneous = 0
    private(set) var peak = 0
    var similarItems: [String: [Track]] = [:]
    func setSimilar(_ items: [String: [Track]]) { similarItems = items }
    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage { SearchPage(tracks: [], nextOffsets: [:], hasMore: []) }
    func charts() async throws -> [MusicChart] { (0..<12).map { MusicChart(id: "\($0)", name: "热歌榜\($0)", coverUrl: "", description: "", updateFrequency: "", trackCount: 50, category: .official) } }
    func chartTracks(id: String) async throws -> [Track] { [] }
    func radioChartTracks(id: String, limit: Int) async throws -> [Track] {
        chartRequests.append((id, limit)); simultaneous += 1; peak = max(peak, simultaneous)
        defer { simultaneous -= 1 }
        try await Task.sleep(for: .milliseconds(5))
        return (0..<limit).map { radioTrack("chart\(id)-\($0)") }
    }
    func resolve(_ track: Track) async throws -> Track { track }
    func lyrics(_ track: Track) async throws -> String { "" }
    func similar(to track: Track) async throws -> [Track] { similarRequests.append(track.id); return similarItems[track.id] ?? [] }
}

final class RadioCacheTests: XCTestCase {
    func testHotPoolUsesTenChartsFiftyTracksFourWorkersAndThirtyMinuteCache() async throws {
        let catalog = RadioCatalogSpy(), clock = TestRadioClock()
        let pool = RadioHotPool(music: catalog, clock: { clock.now() })
        let first = try await pool.tracks()
        XCTAssertEqual(first.count, 200); XCTAssertEqual(first.first?.sourceId, "chart0-0"); XCTAssertEqual(first.last?.sourceId, "chart3-49")
        _ = try await pool.tracks()
        let requests = await catalog.chartRequests, peak = await catalog.peak
        XCTAssertEqual(requests.count, 10); XCTAssertTrue(requests.allSatisfy { $0.1 == 50 }); XCTAssertLessThanOrEqual(peak, 4)
        clock.advance(1_800_001); _ = try await pool.tracks()
        let count = await catalog.chartRequests.count
        XCTAssertEqual(count, 20)
    }
    func testSimilarRoundRobinMergesSeedsAndCachesEmptyAndSuccessfulResponses() async throws {
        let catalog = RadioCatalogSpy(), clock = TestRadioClock()
        let one = radioTrack("seed1"), two = radioTrack("seed2"), common = radioTrack("common")
        await catalog.setSimilar([one.id: [radioTrack("a"), common], two.id: [radioTrack("b"), common]])
        let source = RadioSimilarCandidates(music: catalog, clock: { clock.now() })
        let request = RadioRules.plan(favorites: [one, two], history: RadioHistorySnapshot(), session: RadioSession())
        let candidates = try await source.candidates(settings: RecommendationSettings(), apiKey: "", request: request)
        XCTAssertEqual(candidates.map { $0.resolvedTrack!.sourceId }, ["a", "b", "common"])
        XCTAssertEqual(candidates.last?.matchedSeedIds, Set([one.id, two.id]))
        _ = try await source.candidates(settings: RecommendationSettings(), apiKey: "", request: request)
        let count = await catalog.similarRequests.count
        XCTAssertEqual(count, 2)
        let emptySeed = radioTrack("empty")
        let emptyRequest = RadioRules.plan(favorites: [emptySeed], history: RadioHistorySnapshot(), session: RadioSession())
        _ = try await source.candidates(settings: RecommendationSettings(), apiKey: "", request: emptyRequest)
        _ = try await source.candidates(settings: RecommendationSettings(), apiKey: "", request: emptyRequest)
        clock.advance(30_001)
        _ = try await source.candidates(settings: RecommendationSettings(), apiKey: "", request: emptyRequest)
        let total = await catalog.similarRequests.count
        XCTAssertEqual(total, 4)
    }
    func testHistoryStorageBoundsAndLongTermScoreCap() {
        let now: Int64 = 2_000_000_000_000
        var history = RadioHistory()
        for index in 0..<405 {
            let track = radioTrack("\(index)")
            history.record(RadioFeedbackEvent(track: track, type: .positive, now: now + Int64(index)), inRadio: true, now: now + Int64(index))
        }
        for index in 0..<205 { history.expose(radioTrack("exposure\(index)"), inRadio: true, now: now + 500 + Int64(index)) }
        let snapshot = history.snapshot(now: now + 1_000)
        XCTAssertEqual(snapshot.events.count, 400); XCTAssertEqual(snapshot.events.first?.trackId, "netease:5")
        XCTAssertEqual(history.exposures.count, 200); XCTAssertEqual(history.exposures.first?.trackId, "netease:exposure5")
        XCTAssertEqual(snapshot.tasteProfile.artists.count, 60); XCTAssertEqual(snapshot.tasteProfile.tracks.count, 80)
        for _ in 0..<600 { history.record(RadioFeedbackEvent(track: radioTrack("cap"), type: .strongPositive, now: now + 2_000), inRadio: false, now: now + 2_000) }
        XCTAssertEqual(history.tasteProfile.artists.first?.positiveScore, 999)
    }
    func testOnlyKuwoSeedsHaveNoNeteaseSimilarityFallback() async throws {
        let catalog = RadioCatalogSpy()
        let source = RadioSimilarCandidates(music: catalog, clock: { 2_000_000_000_000 })
        let request = RadioRules.plan(favorites: [Track(source: .kuwo, sourceId: "1", title: "One", artist: "A")], history: RadioHistorySnapshot(), session: RadioSession())
        let candidates = try await source.candidates(settings: RecommendationSettings(), apiKey: "", request: request)
        XCTAssertTrue(candidates.isEmpty)
        let count = await catalog.similarRequests.count
        XCTAssertEqual(count, 0)
    }
}
