import XCTest
import AVFoundation
import PlayerCore
@testable import TwoCentsPlayer

@MainActor
final class PlayerStoreTests: XCTestCase {
    private func storage() -> LibraryStore {
        LibraryStore(url: FileManager.default.temporaryDirectory.appendingPathComponent("TwoCentsTests-\(UUID())/library.json"))
    }

    func testSearchShowsOnlyOneExactArtist() async {
        let model = SearchModel()
        await model.search("2Cents Studio", music: PreviewMusicService())
        XCTAssertEqual(model.artist?.name, "2Cents Studio")
        await model.search("2Cents", music: PreviewMusicService())
        XCTAssertNil(model.artist)
    }

    func testLibraryRestoresFavoritesAndPausedQueueWithoutExpiringURLs() throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        let track = Track(sourceId: "1", title: "Song", artist: "Artist", durationMs: 180_000, audioUrl: "https://example.com/expired")
        var snapshot = LibrarySnapshot()
        snapshot.favorites = [track]; snapshot.recent = [track]; snapshot.queue.replace([track], startingAt: track.id); snapshot.position = 42
        try storage.save(snapshot)
        let restored = PlayerStore(storage: storage, systemIntegration: false)
        XCTAssertEqual(restored.current?.id, track.id)
        XCTAssertEqual(restored.position, 42)
        XCTAssertFalse(restored.isPlaying); XCTAssertFalse(restored.wantsPlayback)
        XCTAssertEqual(restored.favorites.first?.audioUrl, "")
        restored.toggleFavorite(track)
        XCTAssertTrue(try storage.load().favorites.isEmpty)
    }

    func testCorruptLibraryIsPreserved() throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        try FileManager.default.createDirectory(at: storage.url.deletingLastPathComponent(), withIntermediateDirectories: true)
        let original = Data("corrupt library".utf8)
        try original.write(to: storage.url)
        let store = PlayerStore(storage: storage, systemIntegration: false)
        XCTAssertNotNil(store.errorMessage)
        store.toggleFavorite(Track(sourceId: "1", title: "Song", artist: "Artist"))
        XCTAssertEqual(try Data(contentsOf: storage.url), original)
    }

    func testRapidSelectionAndPauseDuringResolveCannotStartOldTrack() async throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        let music = ControlledMusic()
        let engine = AVPlayer()
        let store = PlayerStore(music: music, storage: storage, player: engine, systemIntegration: false)
        let one = Track(sourceId: "1", title: "One", artist: "Artist")
        let two = Track(sourceId: "2", title: "Two", artist: "Artist")
        store.play([one, two], startingAt: one)
        try await music.waitForRequest("1")
        store.next()
        try await music.waitForRequest("2")
        store.pause()
        try await music.complete("2")
        try await music.complete("1")
        for _ in 0..<100 where engine.currentItem == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(store.current?.id, two.id)
        XCTAssertEqual((engine.currentItem?.asset as? AVURLAsset)?.url.lastPathComponent, "twocents-test-2.wav")
        XCTAssertFalse(store.wantsPlayback)
        XCTAssertFalse(store.isPlaying)
    }

    func testSourceFailureRetriesThenAdvancesWithoutNegativeFeedback() async throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        let music = ControlledMusic(), engine = AVPlayer()
        let store = PlayerStore(music: music, storage: storage, player: engine, systemIntegration: false)
        let one = Track(sourceId: "1", title: "One", artist: "Artist", durationMs: 30000)
        let two = Track(sourceId: "2", title: "Two", artist: "Artist", durationMs: 30000)
        store.play([one, two], startingAt: one)
        try await music.waitForRequest("1"); try await music.complete("1")
        for _ in 0..<100 where engine.currentItem == nil { try await Task.sleep(for: .milliseconds(10)) }
        let first = try XCTUnwrap(engine.currentItem)
        NotificationCenter.default.post(name: .AVPlayerItemFailedToPlayToEndTime, object: first)
        try await music.waitForRequest("1"); try await music.complete("1")
        for _ in 0..<100 where engine.currentItem == nil || engine.currentItem === first { try await Task.sleep(for: .milliseconds(10)) }
        NotificationCenter.default.post(name: .AVPlayerItemFailedToPlayToEndTime, object: try XCTUnwrap(engine.currentItem))
        try await music.waitForRequest("2"); try await music.complete("2")
        for _ in 0..<100 where engine.currentItem == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(store.current?.id, two.id)
        XCTAssertTrue(store.wantsPlayback)
        XCTAssertTrue(store.radio.history.events.isEmpty)
        store.pause()
    }

    func testSearchIgnoresLatePreviousQuery() async throws {
        let music = ControlledMusic()
        let model = SearchModel()
        let first = Task { await model.search("old", music: music) }
        try await music.waitForSearch("old")
        let second = Task { await model.search("new", music: music) }
        try await music.waitForSearch("new")
        await music.completeSearch("new")
        await second.value
        await music.completeSearch("old")
        await first.value
        XCTAssertEqual(model.tracks.first?.title, "new")
    }

    func testSteerStartsAndReplansRadioKeepingCurrentTrack() async throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        let music = PreviewMusicService()
        let recommender = StubRecommender()
        let store = PlayerStore(music: music, storage: storage, systemIntegration: false, recommender: recommender)
        let fav = Track(sourceId: "fav", title: "Fav", artist: "Artist", durationMs: 180_000)
        store.toggleFavorite(fav)

        store.setRadioSteer(label: "放松")
        for _ in 0..<200 where !store.radioActive || store.radioLoading {
            try await Task.sleep(for: .milliseconds(10))
        }
        store.pause()
        XCTAssertTrue(store.radioActive)
        XCTAssertEqual(store.radioSteerLabel, "放松")
        XCTAssertEqual(store.current?.sourceId, "b1-0")
        XCTAssertTrue(store.queue.tracks.contains { $0.sourceId == "b1-1" })

        store.setRadioSteer(label: "粤语")
        for _ in 0..<200 where store.radioLoading || store.queue.tracks.count <= 1 || store.queue.tracks.contains(where: { $0.sourceId == "b1-1" }) {
            try await Task.sleep(for: .milliseconds(10))
        }
        store.pause()
        XCTAssertEqual(store.radioSteerLabel, "粤语")
        XCTAssertEqual(store.current?.sourceId, "b1-0")
        XCTAssertFalse(store.queue.tracks.contains { $0.sourceId == "b1-1" })
        XCTAssertFalse(store.queue.tracks.contains { $0.sourceId == "b1-2" })
        XCTAssertGreaterThan(store.queue.tracks.count, 1)
        XCTAssertTrue(store.radio.session?.discardedTrackIds.contains("netease:b1-1") == true)
        XCTAssertTrue(store.radio.session?.discardedTrackIds.contains("netease:b1-2") == true)
    }

    func testEndOfQueueDuringEmptyAutoRefillForcesRetryAndAdvances() async throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        let music = PreviewMusicService()
        let recommender = ControlledRecommender()
        let engine = AVPlayer()
        let store = PlayerStore(music: music, storage: storage, player: engine, systemIntegration: false, recommender: recommender,
                                refillRetryDelay: .milliseconds(50))
        defer { store.pause(); store.stopRadio() }
        store.toggleFavorite(Track(sourceId: "fav", title: "Fav", artist: "Artist", durationMs: 180_000))
        store.startRadio()
        try await recommender.waitForCall(1)
        await recommender.finish(1, ids: ["a"])
        for _ in 0..<200 where engine.currentItem == nil { try await Task.sleep(for: .milliseconds(10)) }
        try await recommender.waitForCall(2)
        NotificationCenter.default.post(name: .AVPlayerItemDidPlayToEndTime, object: try XCTUnwrap(engine.currentItem))
        try await Task.sleep(for: .milliseconds(50))
        await recommender.finish(2, ids: [])
        try await recommender.waitForCall(3)
        await recommender.fail(3)
        try await recommender.waitForCall(4)
        await recommender.finish(4, ids: ["b", "c"])
        for _ in 0..<200 where store.current?.sourceId != "b" { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertTrue(store.radioActive)
        XCTAssertEqual(store.current?.sourceId, "b")
        XCTAssertTrue(store.wantsPlayback)
    }

    func testMidSongStallRecoversAutomatically() async throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        let music = ControlledMusic()
        let engine = AVPlayer()
        let store = PlayerStore(music: music, storage: storage, player: engine, systemIntegration: false,
                                stallTimeout: .milliseconds(120), recoveryDelay: .milliseconds(30))
        defer { store.pause() }
        let track = Track(sourceId: "stalled", title: "Stalled", artist: "Artist", durationMs: 180_000)
        store.play([track], startingAt: track)
        try await music.waitForRequest("stalled")
        try await music.complete("stalled")
        for _ in 0..<200 where engine.currentItem == nil { try await Task.sleep(for: .milliseconds(10)) }
        engine.pause()
        NotificationCenter.default.post(name: .AVPlayerItemPlaybackStalled, object: try XCTUnwrap(engine.currentItem))
        for _ in 0..<200 {
            let pending = await music.hasPending("stalled")
            if engine.timeControlStatus == .playing || pending { break }
            try await Task.sleep(for: .milliseconds(10))
        }
        if await music.hasPending("stalled") {
            try await music.complete("stalled")
            for _ in 0..<200 where engine.currentItem == nil { try await Task.sleep(for: .milliseconds(10)) }
        }
        XCTAssertTrue(store.wantsPlayback)
    }

    func testForegroundStartDoesNotWaitForSlowBackupTracks() async throws {
        let storage = storage()
        defer { try? FileManager.default.removeItem(at: storage.url.deletingLastPathComponent()) }
        let music = ControlledMusic()
        let recommender = StubRecommender()
        let engine = AVPlayer()
        let store = PlayerStore(music: music, storage: storage, player: engine, systemIntegration: false, recommender: recommender)
        defer { store.pause(); store.stopRadio() }
        store.toggleFavorite(Track(sourceId: "fav", title: "Fav", artist: "Artist", durationMs: 180_000))
        store.startRadio()
        try await music.waitForRequest("b1-0")
        try await music.complete("b1-0")
        // Intentionally never complete b1-1 or b1-2; foreground playback must start b1-0 immediately.
        for _ in 0..<200 where engine.currentItem == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(store.current?.sourceId, "b1-0")
        XCTAssertEqual((engine.currentItem?.asset as? AVURLAsset)?.url.lastPathComponent, "twocents-test-b1-0.wav")
    }
}

private actor ControlledRecommender: RadioRecommending {
    private var calls = 0
    private var waiters: [Int: CheckedContinuation<Void, Never>] = [:]
    private var responses: [Int: CheckedContinuation<Result<[String], Error>, Never>] = [:]
    func replenish(settings: RecommendationSettings, apiKey: String, favorites: [Track], history: RadioHistorySnapshot,
                   session: RadioSession, minimum: Int, fastStart: Bool) async throws -> RadioReplenishment {
        calls += 1
        let index = calls
        waiters.removeValue(forKey: index)?.resume()
        let result: Result<[String], Error> = await withCheckedContinuation { responses[index] = $0 }
        let ids = try result.get()
        let recs = ids.map { RadioRecommendation(track: Track(sourceId: $0, title: $0, artist: "Artist \($0)", durationMs: 180_000), reason: "测试") }
        var updated = session; updated.queuedRecommendations += recs
        return RadioReplenishment(appended: recs, suggestionCount: recs.count, updatedSession: updated, exposedSeedIds: favorites.map(\.id), attempts: 1, aiRequests: 0)
    }
    func waitForCall(_ index: Int) async throws {
        if calls >= index { return }
        await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
            if calls >= index { c.resume() } else { waiters[index] = c }
        }
    }
    func finish(_ index: Int, ids: [String]) {
        responses.removeValue(forKey: index)?.resume(returning: .success(ids))
    }
    func fail(_ index: Int) {
        responses.removeValue(forKey: index)?.resume(returning: .failure(PlayerError.message("transient")))
    }
}

private actor StubRecommender: RadioRecommending {
    private var batch = 0
    func replenish(settings: RecommendationSettings, apiKey: String, favorites: [Track], history: RadioHistorySnapshot,
                   session: RadioSession, minimum: Int, fastStart: Bool) async throws -> RadioReplenishment {
        batch += 1
        let prefix = "b\(batch)"
        let count = fastStart ? 3 : 5
        let recs = (0..<count).map {
            RadioRecommendation(track: Track(sourceId: "\(prefix)-\($0)", title: "\(prefix)-\($0)", artist: "Artist \($0)", durationMs: 180_000), reason: "测试")
        }
        var updated = session
        updated.queuedRecommendations += recs
        if let steer = history.listeningContext.steer {
            updated.statusLabel = "按「\(steer.label)」挑选"
        }
        return RadioReplenishment(appended: recs, suggestionCount: recs.count, updatedSession: updated, exposedSeedIds: favorites.map(\.id), attempts: 1, aiRequests: 0)
    }
}

private actor ControlledMusic: MusicServing {
    private var pending: [String: CheckedContinuation<Track, Error>] = [:]
    private var searches: [String: CheckedContinuation<SearchPage, Error>] = [:]
    func hasPending(_ id: String) -> Bool { pending[id] != nil }
    func waitForRequest(_ id: String) async throws {
        for _ in 0..<500 {
            if pending[id] != nil { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        throw PlayerError.message("Timed out waiting for resolution")
    }
    func waitForSearch(_ query: String) async throws {
        for _ in 0..<500 {
            if searches[query] != nil { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        throw PlayerError.message("Timed out waiting for search")
    }
    func complete(_ id: String) async throws {
        let track = Track(sourceId: id, title: id, artist: "Artist")
        let resolved = try await PreviewMusicService().resolve(track)
        let original = URL(string: resolved.audioUrl)!
        let url = original.deletingLastPathComponent().appendingPathComponent("twocents-test-\(id).wav")
        try Data(contentsOf: original).write(to: url, options: .atomic)
        var result = track
        result.audioUrl = url.absoluteString
        pending.removeValue(forKey: id)?.resume(returning: result)
    }
    func completeSearch(_ query: String) {
        searches.removeValue(forKey: query)?.resume(returning: SearchPage(tracks: [Track(sourceId: query, title: query, artist: "Artist")], nextOffsets: [:], hasMore: []))
    }
    func resolve(_ track: Track) async throws -> Track {
        try await withCheckedThrowingContinuation { pending[track.sourceId] = $0 }
    }
    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage {
        try await withCheckedThrowingContinuation { searches[keyword] = $0 }
    }
    func charts() async throws -> [MusicChart] { [] }
    func chartTracks(id: String) async throws -> [Track] { [] }
    func lyrics(_ track: Track) async throws -> String { "" }
    func similar(to track: Track) async throws -> [Track] { [] }
}
