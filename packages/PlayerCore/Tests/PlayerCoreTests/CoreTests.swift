import XCTest
@testable import PlayerCore

final class CoreTests: XCTestCase {
    func testAudioQualityReportsActualFieldsAndLabelsEstimatedBitrate() {
        XCTAssertEqual(AudioQualityInfo(codec: "FLAC", sampleRate: 48000, bitDepth: 24).summary, "无损 · FLAC · 24-bit / 48 kHz")
        XCTAssertEqual(AudioQualityInfo(codec: "FLAC", sampleRate: 44100).summary, "无损 · FLAC · 44.1 kHz")
        XCTAssertEqual(AudioQualityInfo(codec: "MP3", bitRate: 320000, sampleRate: 44100, estimatedBitRate: true).summary, "高音质 · MP3 · 约 320 kbps · 44.1 kHz")
        XCTAssertEqual(AudioQualityInfo(codec: "MP3", bitRate: 128012).summary, "标准音质 · MP3 · 128 kbps")
        XCTAssertEqual(AudioQualityInfo(codec: "MP3", sampleRate: 44100).summary, "MP3 · 44.1 kHz")
    }

    private func fixture(_ name: String) throws -> Data {
        let packages = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent()
        return try Data(contentsOf: packages.appendingPathComponent("contracts/fixtures/\(name).json"))
    }

    func testSharedIdentityContract() throws {
        struct Example: Decodable { let input: Track; let canonicalId: String; let sourceId: String }
        for example in try JSONDecoder().decode([Example].self, from: fixture("track-identity")) {
            XCTAssertEqual(example.input.id, example.canonicalId)
            XCTAssertEqual(example.input.sourceId, example.sourceId)
            let encoded = try JSONSerialization.jsonObject(with: JSONEncoder().encode(example.input)) as! [String: Any]
            XCTAssertEqual(encoded["id"] as? String, example.canonicalId)
        }
    }

    func testSharedPlaybackQualityContract() throws {
        struct Example: Decodable { let catalogMs: Int; let resolvedMs: Int; let isPreview: Bool; let accepted: Bool }
        for example in try JSONDecoder().decode([Example].self, from: fixture("playback-quality")) {
            XCTAssertEqual(PlaybackQuality.accepts(catalogMs: example.catalogMs, resolvedMs: example.resolvedMs, isPreview: example.isPreview), example.accepted)
        }
    }

    func testQueueBoundariesDeduplicationAndPersistence() throws {
        var queue = PlaybackQueue()
        let one = Track(sourceId: "1", title: "One", artist: "A", audioUrl: "https://example.com/expired")
        let two = Track(source: .kuwo, sourceId: "1", title: "Two", artist: "B")
        XCTAssertFalse(queue.select(0))
        queue.replace([one, two, one], startingAt: two.id)
        XCTAssertEqual(queue.tracks.count, 2)
        XCTAssertEqual(queue.current, two)
        XCTAssertFalse(queue.select(-1)); XCTAssertFalse(queue.select(2))
        queue.append([two, Track(sourceId: "3", title: "Three", artist: "C")])
        XCTAssertEqual(queue.remaining, 1)
        let restored = try JSONDecoder().decode(PlaybackQueue.self, from: JSONEncoder().encode(queue.forPersistence))
        XCTAssertEqual(restored.current?.id, two.id)
        XCTAssertTrue(restored.tracks.allSatisfy { $0.audioUrl.isEmpty })
    }

    func testLyricsSupportMultipleTimestampsFractionsOffsetAndWordTags() {
        let lines = Lyrics.parse("[offset:-500]\n[00:01.5][00:03.050]<10,20>你好\n[00:04]再见\n[ar:歌手]")
        XCTAssertEqual(lines.map(\.time), [1, 2.55, 3.5])
        XCTAssertEqual(lines.map(\.text), ["你好", "你好", "再见"])
        XCTAssertNil(Lyrics.currentLine(in: lines, at: 0.5))
        XCTAssertEqual(Lyrics.currentLine(in: lines, at: 3), 1)
        XCTAssertEqual(Lyrics.parse("无时间轴的歌词"), [])
    }

    func testKuwoMatchesAndroidGoldenVectors() throws {
        let query = "user=0&corp=kuwo&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk&p2p=1&type=convert_url2&sig=0&format=mp3&rid=550531860"
        XCTAssertEqual(KuwoCrypto.encryptQuery(query), "3HxQnWXTNdQ6RbicYxLOyHAu64fVpKoBz43BshH4RFaGBPBi+8dZdGuvz4Hu9TAfA75CH9prKR/wLP/IiYIvJoWxgCvU/gETNIqiGvqcuuscRcbgESVmpm7oNjCqzuWEIZJuWAS1Zw6ZU780O6IfHnbSS74FGIR3")
        XCTAssertEqual(KuwoCrypto.lyricsParams("550531860"), "DBYAHlReXEpRUEAeCgxVEgAORRgLG0MXCRgaCwoRAB5UAwEaBAkEBhwaXxcAHVReSAsMAVEkOj0wJjpZXF9bSlRdWllJAgsGHVFY")
        let encoded = "dHA9Y29udGVudA0KcGF0aD0xDQpzY29yZT01DQpwcm92aWRlcj1hDQpscmNfbGVuZ3RoPTM3DQpjYW5kX2xyY19jb3VudD0wDQpscmN4PTENCnNob3c9MQ0KDQp4nPPMCQsLy8lJDXQFMkI8krISg0uMI40j841CDYPDwtIi3Eqcwg1ywvz9cquMopwLSgJtbQHWgxF2"
        XCTAssertEqual(try KuwoCrypto.decodeLyrics(Data(base64Encoded: encoded)!), "[00:01.000]测试歌词\n[00:02.500]第二行")
        XCTAssertEqual(try KuwoCrypto.decodeLyrics(Data("bad response".utf8)), "")
    }

    func testRecommendationEndpointKeepsQueryAndRejectsHTTP() throws {
        XCTAssertEqual(try RecommendationSettings(endpoint: "https://example.com/v1/?region=cn").completionsURL().absoluteString,
                       "https://example.com/v1/chat/completions?region=cn")
        XCTAssertEqual(try RecommendationSettings(endpoint: "https://example.com/chat/completions").completionsURL().path, "/chat/completions")
        XCTAssertThrowsError(try RecommendationSettings(endpoint: "http://example.com").completionsURL())
        XCTAssertThrowsError(try RecommendationSettings(endpoint: "https://user:secret@example.com").completionsURL())
    }

    func testSeedSelectionDiversifiesArtistsAndPrioritizesFavorites() {
        let favorites = [Track(sourceId: "1", title: "One", artist: "A"), Track(sourceId: "2", title: "Two", artist: "A")]
        let recent = [Track(sourceId: "3", title: "Three", artist: "B")]
        XCTAssertEqual(RadioRules.seeds(favorites: favorites + recent, history: RadioHistorySnapshot(), session: RadioSession()).map(\.sourceId), ["1", "3"])
    }

    func testMatchRejectsDifferentArtistsAndVersions() {
        let expected = Track(sourceId: "1", title: "Song", artist: "Artist")
        XCTAssertFalse(MusicService.matches(Track(sourceId: "2", title: "Song", artist: "Other"), expected: expected))
        XCTAssertFalse(MusicService.matches(Track(sourceId: "2", title: "Song (Live)", artist: "Artist"), expected: expected))
        XCTAssertFalse(MusicService.matches(Track(sourceId: "2", title: "Song", artist: ""), expected: expected))
    }
}
