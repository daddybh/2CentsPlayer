import XCTest
import AVFoundation
import AudioToolbox
@testable import PlayerCore

/// Opt-in integration check; normal CI remains deterministic and offline.
final class LiveServiceTests: XCTestCase {
    func testLiveLosslessKuwoStream() async throws {
        guard ProcessInfo.processInfo.environment["RUN_LIVE_MUSIC_TESTS"] == "1" else {
            throw XCTSkip("Set RUN_LIVE_MUSIC_TESTS=1 to contact music providers")
        }
        let track = Track(source: .kuwo, sourceId: "23542423", title: "蓝莲花", artist: "许巍", durationMs: 270_524)
        let resolved = try await MusicService().resolveSource(track)
        let asset = AVURLAsset(url: try XCTUnwrap(URL(string: resolved.audioUrl)))
        let audioTracks = try await asset.loadTracks(withMediaType: .audio)
        let audioTrack = try XCTUnwrap(audioTracks.first)
        let formats = try await audioTrack.load(.formatDescriptions)
        XCTAssertEqual(formats.first.map(CMFormatDescriptionGetMediaSubType), kAudioFormatFLAC)
        let duration = try await asset.load(.duration).seconds
        XCTAssertGreaterThan(duration, 260)

    }

    func testLiveCatalogLyricsAndPlayableStream() async throws {
        guard ProcessInfo.processInfo.environment["RUN_LIVE_MUSIC_TESTS"] == "1" else {
            throw XCTSkip("Set RUN_LIVE_MUSIC_TESTS=1 to contact music providers")
        }
        let service = MusicService()
        let page = try await service.search("蓝莲花 许巍")
        XCTAssertFalse(page.tracks.isEmpty)
        let charts = try await service.charts()
        XCTAssertFalse(charts.isEmpty)
        let track = try XCTUnwrap(page.tracks.first { $0.title == "蓝莲花" && $0.artist.contains("许巍") })
        var incomplete = track
        incomplete.album = ""; incomplete.coverUrl = ""; incomplete.durationMs = 0
        let enriched = try await service.metadata(incomplete)
        XCTAssertEqual(enriched.id, track.id)
        XCTAssertFalse(enriched.album.isEmpty)
        XCTAssertGreaterThan(enriched.durationMs, 0)
        let lyrics = try await service.lyrics(track)
        XCTAssertFalse(Lyrics.parse(lyrics).isEmpty)
        let resolved = try await service.resolve(track)
        XCTAssertEqual(resolved.id, track.id)
        XCTAssertTrue(MusicService.validStream(resolved.audioUrl))
        var request = URLRequest(url: try XCTUnwrap(URL(string: resolved.audioUrl)))
        request.httpMethod = "HEAD"
        request.timeoutInterval = 15
        let (_, response) = try await URLSession.shared.data(for: request)
        XCTAssertTrue((200..<400).contains((response as? HTTPURLResponse)?.statusCode ?? 0))
    }
}
