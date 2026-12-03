import XCTest
@testable import PlayerCore

final class ListeningPreferenceTests: XCTestCase {
    let now: Int64 = 1_800_000_000_000
    func testLegacyMigrationIsIdempotentAndKeepsUnknownDuration() throws {
        let song = radioTrack("legacy", artist: "Singer")
        var history = RadioHistory()
        history.events = [RadioFeedbackEvent(track: song, type: .mildNegative, now: now - RadioClock.dayMs)]
        _ = history.snapshot(now: now)
        let first = history.tasteProfile.memory
        _ = history.snapshot(now: now)
        XCTAssertEqual(first, history.tasteProfile.memory)
        XCTAssertEqual(first?.summaries.first?.count, 1)
        XCTAssertNil(first?.summaries.first?.observedPlayedMs)
    }
    func testSkipStrengthAndRecoveryAndReplay() {
        let song = radioTrack("Song", artist: "Singer")
        func profile(_ heard: Int64) -> TasteProfile {
            var memory = PreferenceMemory()
            memory.record(kind: "MILD_NEGATIVE", subject: song.title, artist: song.artist, timestamp: now, now: now, positionMs: heard, durationMs: 200_000, observedPlayedMs: heard, origin: "recommendation")
            var result = TasteProfile(); result.memory = memory; return result
        }
        var early = profile(5_000)
        XCTAssertGreaterThan(early.preference(for: song, now: now).fatigue, profile(180_000).preference(for: song, now: now).fatigue)
        XCTAssertLessThan(early.preference(for: song, now: now + 24 * 3_600_000).fatigue, 2)
        early.memory?.record(kind: "REPLAY_POSITIVE", subject: song.title, artist: song.artist, timestamp: now + 1, now: now + 1)
        XCTAssertEqual(early.preference(for: song, now: now + 1).fatigue, 0)
        XCTAssertGreaterThan(early.preference(for: song, now: now + 1).intent, 0)
    }
    func testArchivePreservesStagesAndRecentSongIsEligible() throws {
        var memory = PreferenceMemory()
        for heard: Int64 in [5_000, 180_000] { memory.record(kind: "MILD_NEGATIVE", subject: "Song", artist: "Singer", timestamp: now, now: now, positionMs: heard, durationMs: 200_000, observedPlayedMs: heard, origin: "recommendation") }
        memory.compact(now: now + RadioClock.dayMs)
        let restored = try JSONDecoder().decode(PreferenceMemory.self, from: JSONEncoder().encode(memory))
        XCTAssertEqual(Set(restored.summaries.map(\.stage)), ["early", "late"])
        var history = RadioHistorySnapshot(); history.recentTrackIds = ["netease:1"]
        XCTAssertTrue(RadioRules.plan(favorites: [], history: history, session: RadioSession()).avoidTrackIds.isEmpty)
    }
}
