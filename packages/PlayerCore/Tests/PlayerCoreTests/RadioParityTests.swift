import XCTest
@testable import PlayerCore

final class RadioParityTests: XCTestCase {
    private func fixture() throws -> [String: Any] {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        return try Requests.json(Data(contentsOf: root.appendingPathComponent("contracts/fixtures/radio-parity.json")))
    }
    func testFeedbackThresholdsAgainstAndroid() throws {
        for input in try fixture().objects("feedback") {
            let actual: [String: Any] = ["skip": RadioFeedback.skip(positionMs: input.int("positionMs"), durationMs: input.int("durationMs")).rawValue,
                "completion": RadioFeedback.completion(positionMs: input.int("positionMs"), durationMs: input.int("durationMs"))?.rawValue as Any? ?? NSNull()]
            try assertJSON(actual, input.object("expected"), name: String(describing: input))
        }
    }
    func testHistoryAndTasteAgainstAndroid() throws {
        let root = try fixture(), now = Int64(root.int("nowMs"))
        for input in root.objects("histories") {
            var history = try replay(input)
            let snapshot = history.snapshot(now: now)
            let actual: [String: Any] = [
                "events": snapshot.events.map { "\($0.trackId)|\($0.type.rawValue)" },
                "positiveTrackIds": snapshot.positiveTrackIds.sorted(), "negativeTrackIds": snapshot.negativeTrackIds.sorted(),
                "positiveArtistKeys": snapshot.positiveArtistKeys.sorted(), "negativeArtistKeys": snapshot.negativeArtistKeys.sorted(),
                "recentTrackIds": snapshot.recentTrackIds, "recentTrackKeys": snapshot.recentTrackKeys, "recentArtistKeys": snapshot.recentArtistKeys,
                "recentSeedIds": history.recentSeedIds,
                "artists": snapshot.tasteProfile.artists.map { ["key": $0.key, "positive": $0.positiveScore, "negative": $0.negativeScore, "plays": $0.playCount] as [String: Any] },
                "tracks": snapshot.tasteProfile.tracks.map { "\($0.key)|\($0.positive)" }
            ]
            try assertJSON(actual, input.object("expected"), name: input.string("name"))
        }
    }
    func testPlannerScorerAndComposerAgainstAndroid() throws {
        let root = try fixture(), now = Int64(root.int("nowMs"))
        for input in root.objects("rules") {
            var history = try replay(input)
            let snapshot = history.snapshot(now: now)
            let raw = input.object("session")
            var session = RadioSession(sessionId: "test")
            session.queuedRecommendations = try raw.objects("queuedRecommendations").map { RadioRecommendation(track: try track($0.object("track")), reason: $0.string("reason")) }
            session.playedTrackIds = Set(raw.strings("playedTrackIds")); session.skippedTrackIds = Set(raw.strings("skippedTrackIds"))
            session.unavailableTrackIds = Set(raw.strings("unavailableTrackIds")); session.favoritedTrackIds = Set(raw.strings("favoritedTrackIds"))
            session.recentSeedIds = raw.strings("recentSeedIds"); session.usedSeedIds = raw.strings("usedSeedIds")
            let request = RadioRules.plan(favorites: try input.objects("favorites").map(track), history: snapshot, session: session)
            let candidates = try input.objects("candidates").map { item -> RadioResolvedCandidate in
                var result = RadioResolvedCandidate(track: try track(item.object("track")), reason: item.string("reason"), bucket: RadioBucket(rawValue: item.string("bucket"))!)
                result.matchedSeedIds = Set(item.strings("matchedSeedIds")); result.retrievalSources = Set(item.strings("retrievalSources")); result.sourceRank = item.int("sourceRank")
                return result
            }
            let ranked = RadioRules.score(candidates, request: request)
            let queue = RadioRules.compose(existing: session.queuedRecommendations, candidates: ranked, boundary: request.boundaryState)
            let actual: [String: Any] = ["seeds": request.favoriteSeeds.map(\.id), "boundary": request.boundaryState.rawValue,
                "targets": [request.waveTargets.safe, request.waveTargets.adjacent, request.waveTargets.surprise],
                "ranked": ranked.map { ["id": $0.recommendation.track.id, "score": $0.score, "stableKey": $0.stableKey] as [String: Any] },
                "queue": queue.map { $0.recommendation.track.id }, "avoidTrackIds": request.avoidTrackIds.sorted(), "negativeTrackIds": request.negativeTrackIds.sorted()]
            try assertJSON(actual, input.object("expected"), name: input.string("name"))
        }
    }
    private func replay(_ input: [String: Any]) throws -> RadioHistory {
        var history = RadioHistory()
        for op in input.objects("operations") {
            let now = Int64(op.int("timestampMs"))
            switch op.string("action") {
            case "feedback": history.record(RadioFeedbackEvent(track: try track(op.object("track")), type: RadioFeedbackType(rawValue: op.string("type"))!, now: now), inRadio: op["inRadio"] as! Bool, now: now)
            case "exposure": history.expose(try track(op.object("track")), inRadio: op["inRadio"] as! Bool, now: now)
            case "undo": history.undoDislike(trackId: op.string("trackId"), now: now)
            case "seeds": history.recordSeeds(op.strings("ids"))
            default: XCTFail("Unknown operation")
            }
        }
        return history
    }
    private func track(_ value: [String: Any]) throws -> Track { try JSONDecoder().decode(Track.self, from: JSONSerialization.data(withJSONObject: value)) }
    private func assertJSON(_ actual: [String: Any], _ expected: [String: Any], name: String) throws {
        XCTAssertFalse(expected.isEmpty, "Missing Android golden result for \(name)")
        for key in Set(actual.keys).union(expected.keys).sorted() {
            let a = try JSONSerialization.data(withJSONObject: ["value": actual[key] ?? NSNull()], options: .sortedKeys)
            let e = try JSONSerialization.data(withJSONObject: ["value": expected[key] ?? NSNull()], options: .sortedKeys)
            XCTAssertEqual(String(decoding: a, as: UTF8.self), String(decoding: e, as: UTF8.self), "\(name).\(key)")
        }
    }
}
private extension Dictionary where Key == String, Value == Any {
    func strings(_ key: String) -> [String] { self[key] as? [String] ?? [] }
}
