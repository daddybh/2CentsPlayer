import XCTest
@testable import PlayerCore

final class RadioV2Tests: XCTestCase {
    func testSingleSkipDoesNotPunishArtistAndNegativeMemorySurvives() {
        var history = RadioHistory()
        let now: Int64 = 2_000_000_000_000
        let skipped = radioTrack("skip", artist: "Singer")
        history.record(RadioFeedbackEvent(track: skipped, type: .mildNegative, now: now), inRadio: true, now: now)
        XCTAssertFalse(history.snapshot(now: now).negativeTrackIds.contains(skipped.id))
        XCTAssertFalse(history.tasteProfile.artists.contains { $0.negativeScore > 0 })
        let disliked = radioTrack("bad", artist: "Disliked")
        history.record(RadioFeedbackEvent(track: disliked, type: .strongNegative, now: now), inRadio: true, now: now)
        for i in 0..<100 { history.record(RadioFeedbackEvent(track: radioTrack("good\(i)"), type: .strongPositive, now: now), inRadio: false, now: now) }
        XCTAssertTrue(history.tasteProfile.artists.contains { $0.key == "disliked" && $0.negativeScore == 2 })
        XCTAssertTrue(history.tasteProfile.tracks.contains { $0.key == disliked.radioStableKey && !$0.positive })
    }
    func testSessionFeedbackIsSeparateFromEarlierFeedback() {
        var history = RadioHistorySnapshot()
        history.events = [RadioFeedbackEvent(track: radioTrack("old"), type: .positive, now: 90), RadioFeedbackEvent(track: radioTrack("new"), type: .strongPositive, now: 110)]
        var session = RadioSession(); session.startedAtMs = 100
        let request = RadioRules.plan(favorites: [], history: history, session: session)
        XCTAssertEqual(request.sessionFeedback.map(\.trackId), [radioTrack("new").id])
        XCTAssertEqual(request.rawCandidateLimit, 16)
    }
    func testMixedResponsePreservesOrderAndLimitsOutsideSongs() throws {
        let track = radioTrack("existing")
        let entries: [[String: Any]] = [["candidateId": "cand_1"]] + (0..<8).map { ["title": "Outside \($0)", "artist": "Artist \($0)", "bucket": "adjacent"] }
        let raw = String(decoding: try JSONSerialization.data(withJSONObject: ["recommendations": entries]), as: UTF8.self)
        let parsed = try RadioResponseParser.parse(raw, pool: [RadioPoolItem(id: "cand_1", track: track, source: "netease")])
        XCTAssertEqual(parsed.count, 5)
        XCTAssertEqual(parsed.first?.resolvedTrack?.id, track.id)
        XCTAssertTrue(parsed.allSatisfy { $0.retrievalSources.contains("deepseek-ranked") })
    }
    func testArtistSearchUsesArtistTypeAndParsesPortrait() async throws {
        let transport = StubTransport { request in
            XCTAssertTrue(String(decoding: request.httpBody ?? Data(), as: UTF8.self).contains("type=100"))
            return Data(#"{"code":200,"result":{"artists":[{"id":6452,"name":"周杰伦","img1v1Url":"http://example.com/portrait.jpg"}]}}"#.utf8)
        }
        let artists = try await MusicService(transport: transport).searchArtists("周杰伦")
        XCTAssertEqual(artists.first?.id, "6452")
        XCTAssertEqual(artists.first?.coverUrl, "https://example.com/portrait.jpg")
    }
    func testFullPromptLogPreservesContent() throws {
        let id = UUID().uuidString
        let prompt = String(repeating: "完整提示词\n", count: 10000)
        RadioPromptLog.write(id: id, phase: "request", body: ["messages": [["role": "user", "content": prompt]]])
        let directory = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        let file = directory.appendingPathComponent("radio_prompts/\(id).jsonl")
        defer { try? FileManager.default.removeItem(at: file) }
        let value = try Requests.json(Data(contentsOf: file))
        XCTAssertEqual(value.object("body").objects("messages").first?.string("content"), prompt)
    }
}
