import XCTest
@testable import PlayerCore

actor ControlledRadioEngine: RadioRecommending {
    private(set) var calls = 0
    private var pending: CheckedContinuation<RadioReplenishment, Error>?
    private var input: RadioSession?
    func replenish(settings: RecommendationSettings, apiKey: String, favorites: [Track], history: RadioHistorySnapshot,
                   session: RadioSession, minimum: Int, fastStart: Bool) async throws -> RadioReplenishment {
        calls += 1; input = session
        return try await withCheckedThrowingContinuation { pending = $0 }
    }
    func waitForCall(_ count: Int) async throws {
        for _ in 0..<500 {
            if calls >= count && pending != nil { return }
            try await Task.sleep(for: .milliseconds(5))
        }
        throw PlayerError.message("Missing engine request")
    }
    func complete(_ ids: [String]) {
        let recommendations = ids.map { RadioRecommendation(track: radioTrack($0), reason: "Because") }
        var updated = input!
        updated.queuedRecommendations += recommendations
        pending?.resume(returning: RadioReplenishment(appended: recommendations, suggestionCount: ids.count, updatedSession: updated,
            exposedSeedIds: ["netease:seed"], attempts: 1, aiRequests: 0))
        pending = nil
    }
}

final class TestRadioClock: @unchecked Sendable {
    private let lock = NSLock()
    private var time: Int64 = 2_000_000_000_000
    func now() -> Int64 { lock.lock(); defer { lock.unlock() }; return time }
    func advance(_ milliseconds: Int64) { lock.lock(); defer { lock.unlock() }; time += milliseconds }
}

@MainActor final class RadioControllerTests: XCTestCase {
    private let favorite = radioTrack("seed")
    func testStopDuringStartCannotResurrectSession() async throws {
        let engine = ControlledRadioEngine()
        let radio = RadioController(engine: engine)
        let task = Task { try await radio.start(favorites: [favorite], settings: RecommendationSettings(), apiKey: "") }
        try await engine.waitForCall(1)
        XCTAssertTrue(radio.persistence().isActive, "A restart during initial preparation should recover the requested station")
        radio.stop()
        XCTAssertFalse(radio.persistence().isActive)
        await engine.complete(["a", "b"])
        let returned = try await task.value
        XCTAssertTrue(returned.isEmpty); XCTAssertFalse(radio.active); XCTAssertFalse(radio.loading)
    }
    func testRefillMergesFeedbackReceivedWhileAwaitingNetwork() async throws {
        let engine = ControlledRadioEngine()
        let controller = RadioController(engine: engine)
        let start = Task { try await controller.start(favorites: [favorite], settings: RecommendationSettings(), apiKey: "") }
        try await engine.waitForCall(1); await engine.complete(["a", "b"]); _ = try await start.value
        controller.expose(radioTrack("a"))
        let fill = Task { try await controller.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:a") }
        try await engine.waitForCall(2)
        controller.dislike(radioTrack("a")); controller.favorite(radioTrack("b")); controller.expose(radioTrack("b"))
        await engine.complete(["a", "c"])
        let appended = try await fill.value
        XCTAssertEqual(appended.map { $0.track.id }, ["netease:c"])
        XCTAssertEqual(controller.session?.queuedRecommendations.map { $0.track.id }, ["netease:b", "netease:c"])
        XCTAssertTrue(controller.session!.skippedTrackIds.contains("netease:a"))
        XCTAssertTrue(controller.session!.favoritedTrackIds.contains("netease:b"))
        XCTAssertTrue(controller.undoDislike())
        XCTAssertFalse(controller.session!.skippedTrackIds.contains("netease:a"))
    }
    func testNoYieldRetriesAfterFifteenSecondsAndSuccessAvoidsDuplicateFetch() async throws {
        let clock = TestRadioClock(), engine = ControlledRadioEngine()
        let radio = RadioController(engine: engine, clock: { clock.now() })
        let start = Task { try await radio.start(favorites: [favorite], settings: RecommendationSettings(), apiKey: "") }
        try await engine.waitForCall(1); await engine.complete(["a"]); _ = try await start.value
        radio.expose(radioTrack("a"))
        let fill = Task { try await radio.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:a") }
        try await engine.waitForCall(2); await engine.complete([]); _ = try await fill.value
        XCTAssertTrue(radio.degraded)
        _ = try await radio.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:a")
        let callsBefore = await engine.calls
        XCTAssertEqual(callsBefore, 2)
        clock.advance(15_000)
        let retry = Task { try await radio.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:a") }
        try await engine.waitForCall(3); await engine.complete(["b"]); _ = try await retry.value
        XCTAssertFalse(radio.degraded)
    }
    func testFeedbackWeightsReplayAndOrdinaryListeningIsolation() async throws {
        let engine = ControlledRadioEngine(), radio = RadioController(engine: ControlledRadioEngine())
        radio.expose(favorite); radio.favorite(favorite); radio.skip(favorite, positionMs: 31_000, durationMs: 100_000)
        XCTAssertTrue(radio.history.events.isEmpty)
        XCTAssertEqual(radio.history.tasteProfile.artists.first?.positiveScore, 2)
        XCTAssertEqual(radio.history.tasteProfile.artists.first?.negativeScore, 0)
        let active = RadioController(engine: engine)
        let start = Task { try await active.start(favorites: [favorite], settings: RecommendationSettings(), apiKey: "") }
        try await engine.waitForCall(1); await engine.complete(["a"]); _ = try await start.value
        let track = radioTrack("a")
        active.expose(track); active.complete(track, positionMs: 180_000, durationMs: 180_000)
        active.complete(track, positionMs: 180_000, durationMs: 180_000)
        active.replay(track, targetMs: 0, previousMs: 180_000)
        XCTAssertEqual(active.history.events.map(\.type), [.positive, .replayPositive])
        active.markUnavailable(track)
        XCTAssertEqual(active.history.events.count, 2, "Provider failures are not dislikes")
    }
    func testPendingCacheExpiresAndDoesNotPersistStreamURLs() throws {
        let clock = TestRadioClock()
        var session = RadioSession()
        var track = radioTrack("a"); track.audioUrl = "https://example.com/expired"
        session.queuedRecommendations = [RadioRecommendation(track: track), RadioRecommendation(track: radioTrack("b"))]
        session.playedTrackIds = ["netease:b"]
        var persistence = RadioPersistence(); persistence.save(session: session, now: clock.now())
        let loaded = try JSONDecoder().decode(RadioPersistence.self, from: JSONEncoder().encode(persistence))
        XCTAssertEqual(loaded.restoredSession(now: clock.now())?.queuedRecommendations.first?.track.audioUrl, "")
        XCTAssertEqual(loaded.pending.count, 1)
        clock.advance(6 * 3_600_000)
        XCTAssertNotNil(loaded.restoredSession(now: clock.now()))
        persistence.save(session: session, now: clock.now())
        clock.advance(1)
        XCTAssertNil(persistence.restoredSession(now: clock.now()), "An unchanged checkpoint must not extend cache TTL")
    }
    func testLegacyLibraryStillDecodesWithoutRadioField() throws {
        var snapshot = LibrarySnapshot(); snapshot.favorites = [favorite]
        var json = try Requests.json(JSONEncoder().encode(snapshot)); json.removeValue(forKey: "radio")
        let loaded = try JSONDecoder().decode(LibrarySnapshot.self, from: JSONSerialization.data(withJSONObject: json))
        XCTAssertNil(loaded.radio); XCTAssertEqual(loaded.favorites.first?.id, favorite.id)
    }

    func testPreparingRecommendationsDoesNotActivateOrPolluteOrdinaryFeedback() async throws {
        let engine = ControlledRadioEngine()
        let controller = RadioController(engine: engine)
        let task = Task { try await controller.start(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", activate: false) }
        try await engine.waitForCall(1); await engine.complete(["a", "b"]); _ = try await task.value
        XCTAssertFalse(controller.active)
        controller.favorite(radioTrack("a")); controller.expose(radioTrack("a"))
        XCTAssertTrue(controller.history.events.isEmpty)
        XCTAssertFalse(controller.persistence().isActive)
        XCTAssertEqual(controller.activatePrepared()?.map { $0.track.id }, ["netease:a", "netease:b"])
        XCTAssertTrue(controller.active)
    }

    func testExpiredOrAlreadyHeardCacheRequiresRegeneration() {
        let clock = TestRadioClock()
        var persisted = RadioPersistence()
        persisted.isActive = true; persisted.savedAtMs = clock.now() - 7 * 3_600_000
        persisted.pending = [RadioRecommendation(track: favorite)]
        let controller = RadioController(engine: ControlledRadioEngine(), clock: { clock.now() })
        controller.restore(persisted)
        XCTAssertTrue(controller.needsStartupRefresh); XCTAssertFalse(controller.active)
        controller.consumeStartupRefresh()
        XCTAssertFalse(controller.needsStartupRefresh)
        persisted.savedAtMs = clock.now()
        persisted.history.expose(favorite, inRadio: true, now: clock.now())
        controller.restore(persisted)
        XCTAssertTrue(controller.needsStartupRefresh)
        XCTAssertNil(controller.session)
    }

    func testCancellingPendingSettingsRefreshKeepsLiveSessionAndFeedback() async throws {
        let engine = ControlledRadioEngine()
        let radio = RadioController(engine: engine)
        let start = Task { try await radio.start(favorites: [favorite], settings: RecommendationSettings(), apiKey: "") }
        try await engine.waitForCall(1); await engine.complete(["a"]); _ = try await start.value
        let refill = Task { try await radio.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:a", force: true) }
        try await engine.waitForCall(2)
        radio.favorite(radioTrack("a")); radio.cancelPendingWork()
        await engine.complete(["old-result"])
        let discarded = try await refill.value
        XCTAssertTrue(discarded.isEmpty); XCTAssertTrue(radio.active); XCTAssertFalse(radio.loading)
        XCTAssertTrue(radio.session!.favoritedTrackIds.contains("netease:a"))
        XCTAssertFalse(radio.session!.queuedRecommendations.contains { $0.track.sourceId == "old-result" })
    }

    func testSecondWaveAutoRefillTriggersWhenRemainingReturnsToSameCount() async throws {
        let clock = TestRadioClock(), engine = ControlledRadioEngine()
        let radio = RadioController(engine: engine, clock: { clock.now() })
        let start = Task { try await radio.start(favorites: [favorite], settings: RecommendationSettings(), apiKey: "") }
        try await engine.waitForCall(1); await engine.complete(["a", "b", "c", "d"]); _ = try await start.value
        radio.expose(radioTrack("a"))

        // Wave 1: remaining is 3 (b, c, d).
        XCTAssertTrue(radio.canAutoRefill(currentId: "netease:a"))
        let wave1 = Task { try await radio.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:a") }
        try await engine.waitForCall(2)
        XCTAssertFalse(radio.canAutoRefill(currentId: "netease:a"))
        await engine.complete(["e", "f", "g", "h"])
        let appended1 = try await wave1.value
        XCTAssertEqual(appended1.count, 4)
        XCTAssertFalse(radio.canAutoRefill(currentId: "netease:a"))

        // Advance until remaining drops back to 3 (f, g, h).
        for id in ["b", "c", "d", "e"] { radio.expose(radioTrack(id)) }
        XCTAssertTrue(radio.canAutoRefill(currentId: "netease:e"))
        let wave2 = Task { try await radio.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:e") }
        try await engine.waitForCall(3); await engine.complete(["i", "j"])
        let appended2 = try await wave2.value
        XCTAssertEqual(appended2.map { $0.track.sourceId }, ["i", "j"])

        // Empty yield enters 15s cooldown and blocks canAutoRefill until cooldown expires.
        for id in ["f", "g", "h"] { radio.expose(radioTrack(id)) }
        XCTAssertTrue(radio.canAutoRefill(currentId: "netease:h"))
        let emptyWave = Task { try await radio.refill(favorites: [favorite], settings: RecommendationSettings(), apiKey: "", currentId: "netease:h") }
        try await engine.waitForCall(4); await engine.complete([])
        _ = try await emptyWave.value
        XCTAssertFalse(radio.canAutoRefill(currentId: "netease:h"))
        clock.advance(15_000)
        XCTAssertTrue(radio.canAutoRefill(currentId: "netease:h"))
    }
}
