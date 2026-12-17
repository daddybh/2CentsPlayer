import XCTest
@testable import PlayerCore

actor FeatureMusic: MusicServing {
    private(set) var resolveCounts: [String: Int] = [:]
    private(set) var lyricCounts: [String: Int] = [:]
    private(set) var concurrent = 0
    private(set) var peak = 0
    var failures = Set<String>()
    var delays: [String: Duration] = [:]
    var lyricFailure = false
    func fail(_ ids: Set<String>) { failures = ids }
    func setDelays(_ values: [String: Duration]) { delays = values }
    func setLyricFailure(_ value: Bool) { lyricFailure = value }
    func resolve(_ track: Track) async throws -> Track {
        resolveCounts[track.id, default: 0] += 1
        let count = resolveCounts[track.id]!
        concurrent += 1; peak = max(peak, concurrent)
        defer { concurrent -= 1 }
        try await Task.sleep(for: delays[track.sourceId] ?? .milliseconds(track.sourceId == "a" ? 30 : 5))
        if failures.contains(track.id) { throw PlayerError.message("unavailable") }
        var resolved = track
        resolved.audioUrl = "https://media.example/\(track.sourceId)-\(count).mp3"
        return resolved
    }
    func lyrics(_ track: Track) async throws -> String {
        lyricCounts[track.id, default: 0] += 1
        if lyricFailure { throw URLError(.timedOut) }
        return "[00:00.00]作词：测试作者\n[00:01.00]歌词 \(track.title)"
    }
    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage { SearchPage(tracks: [], nextOffsets: [:], hasMore: []) }
    func charts() async throws -> [MusicChart] { [] }
    func chartTracks(id: String) async throws -> [Track] { [] }
    func similar(to track: Track) async throws -> [Track] { [] }
}

final class PlaybackAndLyricsTests: XCTestCase {
    func testThreeSongWindowIsConcurrentOrderedAndSkipsUnavailableTrack() async throws {
        let music = FeatureMusic(); await music.fail(["netease:a"])
        let pipeline = PlaybackPreparation(music: music)
        let results = try await pipeline.window([radioTrack("a"), radioTrack("b"), radioTrack("c"), radioTrack("d")])
        XCTAssertEqual(results.map { $0.original.sourceId }, ["a", "b", "c"])
        XCTAssertNil(results[0].prepared)
        XCTAssertEqual(results.compactMap(\.prepared).first?.track.sourceId, "b")
        let peak = await music.peak
        XCTAssertEqual(peak, 3)
        let counts = await music.resolveCounts
        XCTAssertNil(counts["netease:d"])
    }
    func testPrefetchedLeaseIsReusedThenRefreshedOnExpiryAndExplicitRetry() async throws {
        let music = FeatureMusic(), clock = TestRadioClock()
        let pipeline = PlaybackPreparation(music: music, clock: { clock.now() })
        let track = radioTrack("a")
        _ = try await pipeline.window([track])
        let reused = try await pipeline.prepare(track)
        XCTAssertTrue(reused.track.audioUrl.contains("a-1.mp3"))
        clock.advance(300_001)
        let expired = try await pipeline.prepare(track)
        XCTAssertTrue(expired.track.audioUrl.contains("a-2.mp3"))
        let retried = try await pipeline.prepare(track, force: true)
        XCTAssertTrue(retried.track.audioUrl.contains("a-3.mp3"))
        XCTAssertEqual(retried.catalogDurationMs, track.durationMs)
    }
    func testSimultaneousForegroundAndPrefetchShareOneRequest() async throws {
        let music = FeatureMusic(), track = radioTrack("a")
        let pipeline = PlaybackPreparation(music: music)
        async let one = pipeline.prepare(track)
        async let two = pipeline.prepare(track)
        let values = try await [one, two]
        XCTAssertEqual(values[0].track.audioUrl, values[1].track.audioUrl)
        let counts = await music.resolveCounts
        XCTAssertEqual(counts[track.id], 1)
    }
    func testFailedResolutionDoesNotPoisonCache() async throws {
        let music = FeatureMusic(), track = radioTrack("a")
        let pipeline = PlaybackPreparation(music: music)
        await music.fail([track.id])
        do { _ = try await pipeline.prepare(track); XCTFail("Expected failure") } catch {}
        await music.fail([])
        let value = try await pipeline.prepare(track)
        XCTAssertTrue(value.track.audioUrl.contains("a-2.mp3"))
    }
    func testLyricsCacheIsLRUWithTwentyEntriesAndIndependentRefresh() async throws {
        let music = FeatureMusic()
        let cache = LyricsLibrary(music: music)
        for index in 0..<20 { _ = try await cache.load(radioTrack("\(index)")) }
        _ = try await cache.load(radioTrack("0")) // Touch the oldest entry before inserting #20.
        _ = try await cache.load(radioTrack("20"))
        _ = try await cache.load(radioTrack("0"))
        _ = try await cache.load(radioTrack("1"))
        var counts = await music.lyricCounts
        XCTAssertEqual(counts["netease:0"], 1); XCTAssertEqual(counts["netease:1"], 2)
        _ = try await cache.load(radioTrack("0"), force: true)
        counts = await music.lyricCounts
        XCTAssertEqual(counts["netease:0"], 2)
        let resolves = await music.resolveCounts
        XCTAssertTrue(resolves.isEmpty, "Reloading lyrics must not resolve or restart playback")
    }
    func testLyricErrorsAreRetryableAndNeverCached() async throws {
        let music = FeatureMusic(), track = radioTrack("1")
        let library = LyricsLibrary(music: music)
        await music.setLyricFailure(true)
        do { _ = try await library.load(track); XCTFail("Expected failure") } catch {}
        await music.setLyricFailure(false)
        let content = try await library.load(track)
        XCTAssertEqual(content.credits.first?.role, "作词")
        XCTAssertEqual(content.lines.first?.id, 0)
        let counts = await music.lyricCounts
        XCTAssertEqual(counts[track.id], 2)
    }
    func testCreditsAreSeparatedOnlyAtTheStartAndCappedAtFour() {
        let content = Lyrics.content("[00:00]作词: 甲\n[00:00]作曲：乙\n[00:00]编曲: 丙\n[00:00]制作人: 丁\n[00:00]混音: 戊\n[00:01]第一句\n[00:02]作词：这是正文")
        XCTAssertEqual(content.credits.map(\.role), ["作词", "作曲", "编曲", "制作人"])
        XCTAssertEqual(content.lines.map(\.text), ["第一句", "作词：这是正文"])
        XCTAssertEqual(content.lines.map(\.id), [0, 1])
        XCTAssertEqual(Lyrics.currentLine(in: content.lines, at: 2), content.lines.last?.id)
        XCTAssertEqual(Lyrics.content("[ar:歌手]\n没有时间轴的歌词").plainText, "没有时间轴的歌词")
    }
    func testMetadataMergeKeepsCatalogIdentityDurationAndStream() {
        let original = Track(sourceId: "a", title: "Song", artist: "Artist", durationMs: 180_000, audioUrl: "https://media.example/original")
        let alternate = Track(source: .kuwo, sourceId: "b", title: "Song", artist: "Artist", album: "Album", durationMs: 30_000, coverUrl: "https://image.example/cover")
        let result = original.mergingMetadata(from: alternate)
        XCTAssertEqual(result.id, original.id); XCTAssertEqual(result.durationMs, 180_000)
        XCTAssertEqual(result.audioUrl, original.audioUrl); XCTAssertEqual(result.album, "Album")
    }
    func testRemovingUpcomingUnavailableTracksKeepsCurrentIndexAndHistory() {
        var queue = PlaybackQueue()
        let tracks = [radioTrack("a"), radioTrack("b"), radioTrack("c"), radioTrack("d")]
        queue.replace(tracks, startingAt: tracks[1].id)
        queue.removeUpcoming(ids: Set(tracks.prefix(3).map(\.id)))
        XCTAssertEqual(queue.index, 1); XCTAssertEqual(queue.current?.id, tracks[1].id)
        XCTAssertEqual(queue.tracks.map(\.id), [tracks[0].id, tracks[1].id, tracks[3].id])
    }
    func testFirstPlayableReturnsHeadImmediatelyWithoutWaitingForSlowTrailingTracks() async throws {
        let music = FeatureMusic()
        await music.setDelays(["a": .milliseconds(10), "b": .seconds(5), "c": .seconds(5)])
        let pipeline = PlaybackPreparation(music: music)
        let start = ContinuousClock.now
        let results = try await pipeline.firstPlayable([radioTrack("a"), radioTrack("b"), radioTrack("c")])
        let elapsed = ContinuousClock.now - start
        XCTAssertEqual(results.map(\.original.sourceId), ["a"])
        XCTAssertEqual(results.first?.prepared?.track.sourceId, "a")
        XCTAssertLessThan(elapsed, .milliseconds(500))
    }
    func testFirstPlayableFallsForwardWhenHeadFailsWithoutWaitingForSlowThirdTrack() async throws {
        let music = FeatureMusic()
        await music.fail(["netease:a"])
        await music.setDelays(["a": .milliseconds(25), "b": .milliseconds(10), "c": .seconds(5)])
        let pipeline = PlaybackPreparation(music: music)
        let start = ContinuousClock.now
        let results = try await pipeline.firstPlayable([radioTrack("a"), radioTrack("b"), radioTrack("c")])
        let elapsed = ContinuousClock.now - start
        XCTAssertEqual(results.map(\.original.sourceId), ["a", "b"])
        XCTAssertNil(results[0].prepared)
        XCTAssertEqual(results[1].prepared?.track.sourceId, "b")
        XCTAssertLessThan(elapsed, .milliseconds(500))
    }
    func testFirstPlayablePreservesHeadPriorityWhenBackupResolvesEarlier() async throws {
        let music = FeatureMusic()
        await music.setDelays(["a": .milliseconds(40), "b": .milliseconds(5), "c": .seconds(5)])
        let pipeline = PlaybackPreparation(music: music)
        let start = ContinuousClock.now
        let results = try await pipeline.firstPlayable([radioTrack("a"), radioTrack("b"), radioTrack("c")])
        let elapsed = ContinuousClock.now - start
        XCTAssertEqual(results.map(\.original.sourceId), ["a"])
        XCTAssertEqual(results.first?.prepared?.track.sourceId, "a")
        XCTAssertLessThan(elapsed, .milliseconds(500))
    }
}
