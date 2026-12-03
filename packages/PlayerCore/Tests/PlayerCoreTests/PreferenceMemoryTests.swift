import XCTest
@testable import PlayerCore

final class PreferenceMemoryTests: XCTestCase {
    let now: Int64 = 1_800_000_000_000
    func testRecentSearchesDriveQueriesAndExpire() {
        let time = RadioClock.nowMs
        var history = RadioHistory()
        history.remember(kind: "search", subject: "Old", timestamp: time - 3 * RadioClock.dayMs, now: time)
        history.remember(kind: "search", subject: "Singer A", timestamp: time - 2, now: time)
        history.remember(kind: "search", subject: "Singer B", timestamp: time - 1, now: time)
        history.remember(kind: "search", subject: "Singer A", timestamp: time, now: time)
        let request = RadioRules.plan(favorites: [], history: history.snapshot(now: time), session: RadioSession())
        XCTAssertEqual(RadioAICandidates.queries(request), ["Singer A", "Singer B"])
        XCTAssertEqual(history.tasteProfile.memory?.recentSearchQueries(now: time + 3 * RadioClock.dayMs), [])
    }
    func testRolloverRoundTripAndIdempotency() throws {
        var memory = PreferenceMemory()
        memory.record(kind: "search", subject: "Singer", timestamp: now, now: now)
        memory.record(kind: "search", subject: "Singer", timestamp: now + 1, now: now + 1)
        XCTAssertEqual(memory.today.map(\.lastMs), [now, now + 1])
        memory.compact(now: now + RadioClock.dayMs)
        XCTAssertTrue(memory.today.isEmpty)
        XCTAssertEqual(memory.summaries.first?.count, 2)
        XCTAssertEqual(memory.summaries.first?.firstMs, now)
        let restored = try JSONDecoder().decode(PreferenceMemory.self, from: JSONEncoder().encode(memory))
        memory.compact(now: now + RadioClock.dayMs)
        XCTAssertEqual(restored, memory)
        memory.compact(now: now + 31 * RadioClock.dayMs)
        XCTAssertTrue(memory.summaries.isEmpty)
    }
    func testBoundsAndOverflowPreserveCounts() {
        var memory = PreferenceMemory()
        for i in 0..<510 { memory.record(kind: "play", subject: "song", timestamp: now + Int64(i), now: now + Int64(i)) }
        XCTAssertEqual(memory.today.count, 500)
        XCTAssertEqual(memory.summaries.reduce(0) { $0 + $1.count }, 10)
        memory.compact(now: now + RadioClock.dayMs)
        XCTAssertEqual(memory.summaries.first?.count, 510)
        for i in 0..<100 { memory.record(kind: "search", subject: "query\(i)", timestamp: now, now: now + RadioClock.dayMs) }
        XCTAssertLessThanOrEqual(memory.summaries.count, 64)
    }
    func testLegacyHistoryAndOrdinaryFeedbackReachPrompt() throws {
        let old = Data(#"{"events":[],"exposures":[],"recentSeedIds":[],"tasteProfile":{"artists":[],"tracks":[],"updatedAtMs":0}}"#.utf8)
        var history = try JSONDecoder().decode(RadioHistory.self, from: old)
        let track = radioTrack("song", artist: "Singer")
        history.record(RadioFeedbackEvent(track: track, type: .mildNegative, now: now), inRadio: false, now: now)
        history.remember(kind: "search", subject: "My query", timestamp: now, now: now)
        let request = RadioRules.plan(favorites: [], history: history.snapshot(now: now), session: RadioSession())
        let messages = RadioPrompts.messages(request: request, pool: [], now: now).map { $0["content"] ?? "" }.joined()
        XCTAssertTrue(messages.contains("My query"))
        XCTAssertTrue(messages.contains("mildNegative"))
        XCTAssertTrue(messages.contains("timestampMs=\(now)"))
        XCTAssertTrue(history.events.isEmpty)
    }
}
