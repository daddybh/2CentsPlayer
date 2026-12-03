import XCTest
import CommonCrypto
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

    private static func requestedLevel(_ request: URLRequest) throws -> String {
        let form = String(decoding: request.httpBody!, as: UTF8.self)
        let hex = String(form.dropFirst("params=".count))
        let bytes = Array(hex.utf8)
        let encrypted = Data(stride(from: 0, to: bytes.count, by: 2).map { UInt8(String(decoding: bytes[$0..<$0 + 2], as: UTF8.self), radix: 16)! })
        let key = Data("e82ckenh8dichen8".utf8)
        var output = Data(count: encrypted.count + 16), written = 0
        let capacity = output.count
        let status = output.withUnsafeMutableBytes { out in
            encrypted.withUnsafeBytes { input in
                key.withUnsafeBytes { key in
                    CCCrypt(CCOperation(kCCDecrypt), CCAlgorithm(kCCAlgorithmAES), CCOptions(kCCOptionECBMode | kCCOptionPKCS7Padding), key.baseAddress, key.count,
                            nil, input.baseAddress, encrypted.count, out.baseAddress, capacity, &written)
                }
            }
        }
        XCTAssertEqual(status, CCCryptorStatus(kCCSuccess))
        let payload = String(decoding: output.prefix(written), as: UTF8.self).components(separatedBy: "-36cd479b6b5-")[1]
        return (try JSONSerialization.jsonObject(with: Data(payload.utf8)) as! [String: Any])["level"] as! String
    }

    func testHighQualityFirstAndFallbackToStandardWhenUnavailable() async throws {
        let transport = StubTransport { request in
            let level = try Self.requestedLevel(request)
            if level != "standard" { return Data(#"{"code":200,"data":[{"url":null}]}"#.utf8) }
            return Data(#"{"code":200,"data":[{"url":"https://example.com/full.mp3","time":180000}]}"#.utf8)
        }
        let result = try await MusicService(transport: transport).resolveSource(Track(sourceId: "123", title: "Song", artist: "Artist", durationMs: 180_000))
        XCTAssertEqual(result.audioUrl, "https://example.com/full.mp3")
        let requests = await transport.requests
        XCTAssertEqual(try requests.map(Self.requestedLevel), ["lossless", "exhigh", "standard"])
    }

    func testCompleteProviderDowngradeDoesNotTriggerExtraRequests() async throws {
        let transport = StubTransport { request in
            XCTAssertEqual(try Self.requestedLevel(request), "lossless")
            return Data(#"{"code":200,"data":[{"url":"https://example.com/high.mp3","level":"exhigh","time":180000}]}"#.utf8)
        }
        _ = try await MusicService(transport: transport).resolveSource(Track(sourceId: "123", title: "Song", artist: "Artist", durationMs: 180_000))
        let count = await transport.requests.count
        XCTAssertEqual(count, 1)
    }

    func testQueryPreservesLiteralPlusInEncryptedKuwoParameters() throws {
        let request = try Requests.make("http://mobi.kuwo.cn/mobi.s", query: ["q": "a+b/c==", "f": "kuwo"])
        XCTAssertTrue(request.url!.absoluteString.contains("a%2Bb"))
        XCTAssertEqual(URLComponents(url: request.url!, resolvingAgainstBaseURL: false)!.queryItems!.first { $0.name == "q" }?.value, "a+b/c==")
    }

    func testKuwoFallsBackFromLosslessTo320ThenStandard() async throws {
        let prefix = "user=0&corp=kuwo&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk&p2p=1&type=convert_url2&sig=0&"
        let formats = ["format=flac&br=2000kflac", "format=mp3&br=320kmp3", "format=mp3"]
        let queries = formats.map { KuwoCrypto.encryptQuery(prefix + $0 + "&rid=456") }
        let transport = StubTransport { request in
            let q = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)!.queryItems!.first { $0.name == "q" }!.value!
            return Data((q == queries.last ? "url=http://example.com/full.mp3\r\n" : "result=unavailable").utf8)
        }
        let result = try await MusicService(transport: transport).resolveSource(Track(source: .kuwo, sourceId: "456", title: "Song", artist: "Artist"))
        XCTAssertEqual(result.audioUrl, "http://example.com/full.mp3")
        let requests = await transport.requests
        XCTAssertEqual(requests.map { URLComponents(url: $0.url!, resolvingAgainstBaseURL: false)!.queryItems!.first { $0.name == "q" }!.value! }, queries)
    }

    func testQualityFallbackDoesNotSwallowCancellation() async {
        let transport = StubTransport { _ in throw CancellationError() }
        do { _ = try await MusicService(transport: transport).resolveSource(Track(sourceId: "123", title: "Song", artist: "Artist")); XCTFail("Must cancel") }
        catch { XCTAssertTrue(error is CancellationError) }
        let count = await transport.requests.count
        XCTAssertEqual(count, 1)
    }

    func testPopularArtistsPreserveProviderRankAndFilterInvalidDuplicates() async throws {
        let transport = StubTransport { request in
            XCTAssertEqual(request.url?.path, "/api/artist/top")
            return Data(#"{"code":200,"artists":[{"id":9,"name":" First ","musicSize":1,"img1v1Url":"http://example.com/9.jpg"},{"id":2,"name":"Second","musicSize":999},{"id":0,"name":"Invalid"},{"id":9,"name":"Duplicate"},{"id":7,"name":"Third","picUrl":"http://example.com/7.jpg"}]}"#.utf8)
        }
        let artists = try await MusicService(transport: transport).popularArtists()
        XCTAssertEqual(artists.map(\.id), ["9", "2", "7"])
        XCTAssertEqual(artists.map(\.rank), [1, 2, 5])
        XCTAssertEqual(artists.first?.name, "First")
        XCTAssertEqual(artists.last?.coverUrl, "https://example.com/7.jpg")
    }

    func testArtistTracksParseLegacySongFields() async throws {
        let service = MusicService(transport: StubTransport { request in
            XCTAssertEqual(request.url?.path, "/api/artist/9")
            return Data(#"{"code":200,"hotSongs":[{"id":7,"name":"Song","artists":[{"name":"Artist"}],"album":{"name":"Album"},"duration":180000}]}"#.utf8)
        })
        let tracks = try await service.artistTracks(id: "9")
        XCTAssertEqual(tracks.first?.artist, "Artist")
        XCTAssertEqual(tracks.first?.durationMs, 180_000)
    }

    func testMalformedArtistResponseThrows() async {
        let service = MusicService(transport: StubTransport { _ in Data(#"{"code":200}"#.utf8) })
        do { _ = try await service.popularArtists(); XCTFail("Missing artists must fail") } catch {}
        do { _ = try await service.artistTracks(id: "9"); XCTFail("Missing songs must fail") } catch {}
        do { _ = try await service.artistTracks(id: "../9"); XCTFail("Invalid ID must fail") } catch {}
    }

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

    func testAlternateSourceRetriesTitleOnlyAfterFullCreditSearchFails() async throws {
        let transport = StubTransport { request in
            let url = request.url!
            if url.path.contains("searchMusic") {
                let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "all" }?.value
                if query == "Song Artist" { throw URLError(.timedOut) }
                XCTAssertEqual(query, "Song")
                return Data(Self.kuwo.utf8)
            }
            if url.host == "mobi.kuwo.cn" { return Data("url=http://example.com/full.mp3\r\n".utf8) }
            throw URLError(.cannotConnectToHost)
        }
        let original = Track(sourceId: "123", title: "Song", artist: "Artist", durationMs: 240000)
        let resolved = try await MusicService(transport: transport).resolve(original)
        XCTAssertEqual(resolved.id, original.id)
        XCTAssertEqual(resolved.artist, original.artist)
        XCTAssertEqual(resolved.audioUrl, "http://example.com/full.mp3")
        let queries = await transport.requests.filter { $0.url?.path.contains("searchMusic") == true }
        XCTAssertEqual(queries.count, 2)
    }

    func testTitleOnlyFallbackRejectsDifferentArtist() async throws {
        let transport = StubTransport { request in
            if request.url!.path.contains("searchMusic") {
                return Data(#"{"abslist":[{"MUSICRID":"MUSIC_456","SONGNAME":"Song","ARTIST":"Unrelated","DURATION":"240"}]}"#.utf8)
            }
            throw URLError(.cannotConnectToHost)
        }
        do {
            _ = try await MusicService(transport: transport).resolve(Track(sourceId: "123", title: "Song", artist: "Artist"))
            XCTFail("Must not substitute a different artist")
        } catch {}
        let requests = await transport.requests
        XCTAssertFalse(requests.contains { $0.url?.host == "mobi.kuwo.cn" })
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
        XCTAssertEqual(requests.map { $0.url!.host! }, Array(repeating: "interface3.music.163.com", count: 3) + Array(repeating: "www.cunyuapi.top", count: 3) + Array(repeating: "api-v2.cenguigui.cn", count: 3) + ["www.kuwo.cn", "mobi.kuwo.cn"])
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
        XCTAssertEqual(count, 11) // Nine provider tiers plus full-credit and title-only searches.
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
        XCTAssertEqual(requests.count, 7)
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
