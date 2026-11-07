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
}

private actor ControlledMusic: MusicServing {
    private var pending: [String: CheckedContinuation<Track, Error>] = [:]
    private var searches: [String: CheckedContinuation<SearchPage, Error>] = [:]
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
