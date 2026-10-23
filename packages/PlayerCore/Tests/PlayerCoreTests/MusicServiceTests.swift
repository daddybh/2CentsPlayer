import XCTest
@testable import PlayerCore

actor StubTransport: HTTPTransport {
    private(set) var requests: [URLRequest] = []
    let respond: @Sendable (URLRequest) throws -> Data
    init(_ respond: @escaping @Sendable (URLRequest) throws -> Data) { self.respond = respond }
    func data(for request: URLRequest) async throws -> Data { requests.append(request); return try respond(request) }
}

final class MusicServiceTests: XCTestCase {
    private static let netease = #"{"code":200,"result":{"songs":[{"id":123,"name":"Song","ar":[{"name":"Artist"}],"al":{"name":"Album","picUrl":"http://example.com/a.jpg"},"dt":240000}]}}"#
    private static let kuwo = #"{"abslist":[{"MUSICRID":"MUSIC_456","SONGNAME":"Song","ARTIST":"Artist","DURATION":"240"},{"MUSICRID":"MUSIC_789","SONGNAME":"Another","ARTIST":"Other","DURATION":"120"}]}"#

    func testSearchMergesSourcesAndKeepsCanonicalIdentity() async throws {
        let transport = StubTransport { request in Data((request.url!.host == "music.163.com" ? Self.netease : Self.kuwo).utf8) }
        let page = try await MusicService(transport: transport).search("Song & Artist")
        XCTAssertEqual(page.tracks.map(\.id), ["netease:123", "kuwo:789"])
        XCTAssertEqual(page.tracks[0].coverUrl, "https://example.com/a.jpg")
        XCTAssertEqual(page.tracks[1].durationMs, 120_000)
        XCTAssertTrue(page.hasMore.isEmpty)
        let requests = await transport.requests
        let body = String(decoding: requests.first { $0.httpMethod == "POST" }!.httpBody!, as: UTF8.self)
        XCTAssertTrue(body.contains("Song%20%26%20Artist"))
    }

    func testSingleSourceFailureStillReturnsResultsAndRetriesSameOffset() async throws {
        let transport = StubTransport { request in
            if request.url!.host == "music.163.com" { throw URLError(.timedOut) }
            return Data(Self.kuwo.utf8)
        }
        let page = try await MusicService(transport: transport).search("Song", offsets: [.netease: 40, .kuwo: 20])
        XCTAssertEqual(page.tracks.count, 2)
        XCTAssertEqual(page.nextOffsets[.netease], 40)
        XCTAssertEqual(page.nextOffsets[.kuwo], 22)
        XCTAssertEqual(page.hasMore, [.netease])
        XCTAssertFalse(page.warnings.isEmpty)
        let requests = await transport.requests
        XCTAssertTrue(requests.contains { $0.url?.query?.contains("pn=1") == true })
    }

    func testAllSourceFailuresThrowAndCancellationIsNotSwallowed() async {
        let unavailable = MusicService(transport: StubTransport { _ in throw URLError(.notConnectedToInternet) })
        do { _ = try await unavailable.search("Song"); XCTFail("Must fail") } catch {}
        let cancelled = MusicService(transport: StubTransport { _ in throw CancellationError() })
        do { _ = try await cancelled.search("Song"); XCTFail("Must cancel") }
        catch { XCTAssertTrue(error is CancellationError) }
    }

    func testPreviewRejectedAndMatchingFallbackKeepsOriginalIdentity() async throws {
        let transport = StubTransport { request in
            let path = request.url!.path
            if path.contains("/eapi/") { return Data(#"{"code":200,"data":[{"id":123,"url":"https://example.com/preview.mp3","time":30000,"freeTrialInfo":{"start":0}}]}"#.utf8) }
            if path.contains("searchMusic") { return Data(Self.kuwo.utf8) }
            return Data("url=http://example.com/full.mp3\r\n".utf8)
        }
        let track = Track(sourceId: "123", title: "Song", artist: "Artist", durationMs: 240_000)
        let resolved = try await MusicService(transport: transport).resolve(track)
        XCTAssertEqual(resolved.id, track.id)
        XCTAssertEqual(resolved.audioUrl, "http://example.com/full.mp3")
        let requests = await transport.requests
        XCTAssertEqual(requests.map { $0.url!.host! }, ["interface3.music.163.com", "www.cunyuapi.top", "api-v2.cenguigui.cn", "www.kuwo.cn", "mobi.kuwo.cn"])
    }

    func testUnavailableSongDoesNotPlayUnrelatedFallback() async throws {
        let transport = StubTransport { request in
            if request.url!.path.contains("/eapi/") { return Data(#"{"code":200,"data":[{"url":null}]}"#.utf8) }
            return Data(Self.kuwo.utf8)
        }
        do {
            _ = try await MusicService(transport: transport).resolve(Track(sourceId: "123", title: "Song", artist: "Different Artist"))
            XCTFail("Must reject unrelated recordings")
        } catch {}
        let count = await transport.requests.count
        XCTAssertEqual(count, 4)
    }

    func testChartsClassifyAndParseLegacySimilarSongFields() async throws {
        let transport = StubTransport { request in
            if request.url!.path.contains("toplist") {
                return Data(#"{"code":200,"list":[{"id":1,"name":"飙升榜","ToplistType":"S","trackCount":100},{"id":2,"name":"Billboard榜"},{"id":0,"name":"invalid"}]}"#.utf8)
            }
            return Data(#"{"code":200,"songs":[{"id":7,"name":"Similar","artists":[{"name":"Artist"}],"album":{"name":"Album"},"duration":180000}]}"#.utf8)
        }
        let service = MusicService(transport: transport)
        let charts = try await service.charts()
        XCTAssertEqual(charts.map(\.category), [.official, .global])
        let tracks = try await service.similar(to: Track(sourceId: "123", title: "Song", artist: "Artist"))
        XCTAssertEqual(tracks.first?.durationMs, 180_000)
        XCTAssertEqual(tracks.first?.artist, "Artist")
    }

    func testSimilarServiceFailureFallsBackToArtistSearch() async throws {
        let transport = StubTransport { request in
            if request.url!.path.contains("simiSong") { throw URLError(.timedOut) }
            return Data((request.url!.host == "music.163.com" ? Self.netease : Self.kuwo).utf8)
        }
        let tracks = try await MusicService(transport: transport).similar(to: Track(sourceId: "123", title: "Song", artist: "Artist"))
        XCTAssertFalse(tracks.isEmpty)
        XCTAssertFalse(tracks.contains { $0.id == "netease:123" })
        let request = await transport.requests.first { $0.url!.path.contains("simiSong") }
        XCTAssertEqual(request?.httpMethod, "POST")
        XCTAssertEqual(request?.httpBody, Data("songid=123".utf8))
    }

    func testThirdPartyPlaybackFallbackRejectsShortAudioBeforeTryingNextProvider() async throws {
        let transport = StubTransport { request in
            switch request.url!.host! {
            case "interface3.music.163.com": return Data(#"{"code":200,"data":[{"url":null}]}"#.utf8)
            case "www.cunyuapi.top": return Data(#"{"song_file_url":"https://example.com/preview.mp3","lyric":"[00:30.00]Preview"}"#.utf8)
            case "api-v2.cenguigui.cn": return Data(#"{"data":{"url":"http://example.com/full.mp3","duration":"04:00"}}"#.utf8)
            default: XCTFail("Must not reach cross-source search"); return Data("{}".utf8)
            }
        }
        let track = Track(sourceId: "123", title: "Song", artist: "Artist", durationMs: 240_000)
        let result = try await MusicService(transport: transport).resolve(track)
        XCTAssertEqual(result.id, track.id); XCTAssertEqual(result.audioUrl, "https://example.com/full.mp3")
        XCTAssertEqual(result.durationMs, 240_000)
        let requests = await transport.requests
        XCTAssertEqual(requests.count, 3)
    }

    func testLyricsFallbackWorksWhenPreferredSourceIsEmptyOrFails() async throws {
        for failPrimary in [false, true] {
            let transport = StubTransport { request in
                if request.url!.host == "music.163.com" {
                    if failPrimary { throw URLError(.timedOut) }
                    return Data(#"{"code":200,"lrc":{"lyric":""}}"#.utf8)
                }
                if request.url!.host == "www.kuwo.cn" { return Data(Self.kuwo.utf8) }
                return Data(base64Encoded: "dHA9Y29udGVudA0KcGF0aD0xDQpzY29yZT01DQpwcm92aWRlcj1hDQpscmNfbGVuZ3RoPTM3DQpjYW5kX2xyY19jb3VudD0wDQpscmN4PTENCnNob3c9MQ0KDQp4nPPMCQsLy8lJDXQFMkI8krISg0uMI40j841CDYPDwtIi3Eqcwg1ywvz9cquMopwLSgJtbQHWgxF2")!
            }
            let lyric = try await MusicService(transport: transport).lyrics(Track(sourceId: "123", title: "Song", artist: "Artist"))
            XCTAssertTrue(lyric.contains("测试歌词"))
            let requests = await transport.requests
            XCTAssertEqual(requests.last?.url?.host, "newlyric.kuwo.cn")
        }
    }

    func testMetadataEnrichmentPreservesOriginalIdentityAndKnownDuration() async throws {
        let transport = StubTransport { request in Data((request.url!.host == "music.163.com" ? Self.netease : Self.kuwo).utf8) }
        let original = Track(source: .kuwo, sourceId: "456", title: "Song", artist: "Artist", durationMs: 180_000, audioUrl: "https://example.com/original.mp3")
        let enriched = try await MusicService(transport: transport).metadata(original)
        XCTAssertEqual(enriched.id, original.id); XCTAssertEqual(enriched.audioUrl, original.audioUrl)
        XCTAssertEqual(enriched.durationMs, 180_000); XCTAssertEqual(enriched.album, "Album")
        XCTAssertEqual(enriched.coverUrl, "https://example.com/a.jpg")
    }

    func testOptionalMetadataFailureDoesNotPreventPlayback() async throws {
        let original = Track(sourceId: "1", title: "Song", artist: "Artist")
        let service = MusicService(transport: StubTransport { _ in throw URLError(.notConnectedToInternet) })
        let unchanged = try await service.metadata(original)
        XCTAssertEqual(unchanged, original)
    }
}
