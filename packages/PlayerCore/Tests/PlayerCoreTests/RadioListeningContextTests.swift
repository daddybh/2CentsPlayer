import XCTest
@testable import PlayerCore

final class RadioListeningContextTests: XCTestCase {
    private let now: Int64 = 1_800_000_000_000
    private let hour = RadioListeningContextBuilder.hourMs
    private let day = RadioListeningContextBuilder.dayMs

    private func skip(_ title: String, _ artist: String, at: Int64, heardMs: Int64, duration: Int64 = 200_000, origin: String = "recommendation") -> RadioFeedbackEvent {
        RadioFeedbackEvent(trackId: "netease:\(title)", artistKey: artist.lowercased(), type: .mildNegative, timestampMs: at, title: title, artist: artist,
                           positionMs: heardMs, durationMs: duration, observedPlayedMs: heardMs, origin: origin)
    }

    private func done(_ title: String, _ artist: String, at: Int64) -> RadioFeedbackEvent {
        RadioFeedbackEvent(trackId: "netease:\(title)", artistKey: artist.lowercased(), type: .positive, timestampMs: at, title: title, artist: artist,
                           positionMs: 190_000, durationMs: 200_000, observedPlayedMs: 190_000)
    }

    func testEarlySkipIsSuppressedForTwoWeeksButLateSkipIsNot() {
        let context = RadioListeningContextBuilder.build(
            nowMs: now,
            memory: nil,
            events: [
                skip("早跳", "A", at: now - 10 * day, heardMs: 3_000),
                skip("太久以前", "A", at: now - 20 * day, heardMs: 3_000),
                skip("快听完", "B", at: now - 1 * day, heardMs: 180_000),
                skip("中段", "C", at: now - 2 * day, heardMs: 60_000),
                skip("中段过期", "C", at: now - 5 * day, heardMs: 60_000),
            ],
            exposures: []
        )
        XCTAssertTrue(context.suppressedKeys.contains(radioBaseTrackKey(title: "早跳", artist: "A")))
        XCTAssertFalse(context.suppressedKeys.contains(radioBaseTrackKey(title: "太久以前", artist: "A")))
        XCTAssertFalse(context.suppressedKeys.contains(radioBaseTrackKey(title: "快听完", artist: "B")))
        XCTAssertTrue(context.suppressedKeys.contains(radioBaseTrackKey(title: "中段", artist: "C")))
        XCTAssertFalse(context.suppressedKeys.contains(radioBaseTrackKey(title: "中段过期", artist: "C")))
    }

    func testSongSkippedTwiceIsSuppressedForAMonth() {
        let context = RadioListeningContextBuilder.build(
            nowMs: now,
            memory: nil,
            events: [
                skip("慢慢离开你", "金润吉", at: now - 25 * day, heardMs: 60_000),
                skip("慢慢离开你", "金润吉", at: now - 20 * day, heardMs: 60_000),
            ],
            exposures: []
        )
        XCTAssertTrue(context.suppressedKeys.contains(radioBaseTrackKey(title: "慢慢离开你", artist: "金润吉")))
    }

    func testUndoNegativeLiftsSuppression() {
        var memory = PreferenceMemory()
        memory.record(kind: "undoNegative", subject: "早跳", artist: "A", timestamp: now - hour, now: now)
        let context = RadioListeningContextBuilder.build(
            nowMs: now,
            memory: memory,
            events: [skip("早跳", "A", at: now - 2 * hour, heardMs: 2_000)],
            exposures: []
        )
        XCTAssertFalse(context.suppressedKeys.contains(radioBaseTrackKey(title: "早跳", artist: "A")))
    }

    func testAnythingPlayedInLastTwelveHoursIsHeardRecentlyRegardlessOfSource() {
        var history = RadioHistory()
        let ordinaryTrack = Track(sourceId: "1", title: "那年夏天", artist: "许飞", durationMs: 200_000)
        let oldTrack = Track(sourceId: "2", title: "人间", artist: "许飞", durationMs: 200_000)
        history.expose(oldTrack, inRadio: true, now: now - 13 * hour)
        history.expose(ordinaryTrack, inRadio: false, now: now - 2 * hour)
        let snapshot = history.snapshot(now: now)
        XCTAssertTrue(snapshot.listeningContext.heardRecentlyKeys.contains(radioBaseTrackKey(title: "那年夏天", artist: "许飞")))
        XCTAssertFalse(snapshot.listeningContext.heardRecentlyKeys.contains(radioBaseTrackKey(title: "人间", artist: "许飞")))
        XCTAssertEqual(snapshot.listeningContext.trackIdsByKey[radioBaseTrackKey(title: "那年夏天", artist: "许飞")], "netease:1")
    }

    func testHotAndColdArtistsComeFromTheLastThreeHours() {
        let context = RadioListeningContextBuilder.build(
            nowMs: now,
            memory: nil,
            events: [
                done("Going home", "Kenny G", at: now - 30 * 60_000),
                done("Sentimental", "Kenny G", at: now - 20 * 60_000),
                skip("赛勒斯的爱", "张敬轩", at: now - 15 * 60_000, heardMs: 500),
                skip("俏郎君", "张敬轩", at: now - 14 * 60_000, heardMs: 500),
                done("旧的", "Old", at: now - 5 * hour),
                done("旧的2", "Old", at: now - 5 * hour + 1),
            ],
            exposures: []
        )
        XCTAssertEqual(context.hotArtistKeys, ["kenny g"])
        XCTAssertEqual(context.coldArtistKeys, ["张敬轩"])
        XCTAssertEqual(context.recentCompletions.first?.title, "Sentimental")
        XCTAssertEqual(context.recentEarlySkips.count, 2)
    }

    func testAnotherVersionOfAHeardSongIsAlsoBlocked() {
        let context = RadioListeningContextBuilder.build(
            nowMs: now,
            memory: nil,
            events: [skip("后会友期 (综艺《后会友期》片尾曲)", "许飞", at: now - hour, heardMs: 22_000)],
            exposures: []
        )
        XCTAssertTrue(context.suppressedKeys.contains(radioBaseTrackKey(title: "后会友期 (DEMO版)", artist: "许飞")))
        XCTAssertEqual(radioBaseTrackKey(title: "Love Story", artist: "Taylor Swift"), radioBaseTrackKey(title: "Love Story (Taylor's Version)", artist: "Taylor Swift"))
    }

    func testSteerExpiresAfterSixHoursAndContentFarmTitlesAreFiltered() {
        let fresh = RadioSteer.custom("下雨天的爵士", nowMs: now - hour)
        let stale = RadioSteer.custom("下雨天的爵士", nowMs: now - 7 * hour)
        XCTAssertEqual(RadioListeningContextBuilder.build(nowMs: now, memory: nil, events: [], exposures: [], steer: fresh).steer?.label, "下雨天的爵士")
        XCTAssertNil(RadioListeningContextBuilder.build(nowMs: now, memory: nil, events: [], exposures: [], steer: stale).steer)

        let relaxSteer = RadioSteer.preset("放松", nowMs: now)
        let snapshot = RadioHistorySnapshot(evaluatedAtMs: now, listeningContext: RadioListeningContext(nowMs: now, steer: relaxSteer))
        let request = RadioRules.plan(favorites: [Track(sourceId: "1", title: "春秋", artist: "张敬轩")], history: snapshot, session: RadioSession(startedAtMs: now), includeSessionExclusions: true)
        let spam = RadioRetrievedCandidate(track: Track(sourceId: "spam", title: "轻音乐 放松（古筝静心纯音乐）", artist: "轻松音乐", durationMs: 200_000), sources: [RadioSources.steer])
        let clean = RadioRetrievedCandidate(track: Track(sourceId: "clean", title: "城南花已开", artist: "三亩地", durationMs: 200_000), sources: [RadioSources.steer])
        let filtered = RadioCandidateRanker().filter([spam, clean], request: request)
        XCTAssertEqual(filtered.map(\.track.title), ["城南花已开"])
    }

    func testDjPromptIsCompactAndParsesBothPickForms() throws {
        let snapshot = RadioHistorySnapshot(evaluatedAtMs: now, listeningContext: RadioListeningContext(nowMs: now, steer: RadioSteer.preset("放松", nowMs: now)))
        let request = RadioRules.plan(
            favorites: [Track(sourceId: "1", title: "春秋", artist: "张敬轩")],
            history: snapshot,
            session: RadioSession(startedAtMs: now),
            includeSessionExclusions: true
        )
        let shortlist = (1...40).map {
            RadioRetrievedCandidate(track: Track(sourceId: "\($0)", title: "歌曲\($0)", artist: "歌手\($0)"), sources: [RadioSources.similar], seedTitle: "春秋", familiarity: "新歌手")
        }
        let prompt = RadioDjPrompt.system(batchSize: 8, maxOutOfPool: RadioDjPrompt.maxOutOfPool(for: request)) + RadioDjPrompt.user(request: request, shortlist: shortlist)
        XCTAssertLessThan(prompt.count, 4_000)
        XCTAssertTrue(prompt.contains("轻松舒缓"))

        let parsed = try RadioDjPrompt.parse("""
            ```json
            {"intent":"放松一下","picks":[{"id":"c3","r":"安静"},{"t":"晴天","a":"周杰伦","r":"经典"},{"r":"缺字段"}]}
            ```
            """)
        XCTAssertEqual(parsed.intent, "放松一下")
        XCTAssertEqual(parsed.picks.count, 2)
        XCTAssertEqual(RadioDjPrompt.candidateIndex(parsed.picks[0].candidateId), 2)
        XCTAssertTrue(parsed.picks[1].isOutOfPool)
    }

    @MainActor
    func testConsecutiveEarlySkipsTriggerReplanAndDiscardUpcoming() async throws {
        let engine = ControlledRadioEngine()
        let controller = RadioController(engine: engine)
        let fav = Track(sourceId: "seed", title: "Seed", artist: "Singer", durationMs: 180_000)
        let start = Task { try await controller.start(favorites: [fav], settings: RecommendationSettings(), apiKey: "") }
        try await engine.waitForCall(1)
        await engine.complete(["a", "b", "c", "d", "e"])
        _ = try await start.value

        controller.skip(radioTrack("a"), positionMs: 5_000, durationMs: 180_000)
        XCTAssertFalse(controller.shouldReplanAfterSkip)
        controller.skip(radioTrack("b"), positionMs: 4_000, durationMs: 180_000)
        XCTAssertTrue(controller.shouldReplanAfterSkip)

        controller.replan(retainedIds: ["netease:c"], statusLabel: "收到，换个方向…")
        XCTAssertEqual(controller.session?.queuedRecommendations.map(\.track.id), ["netease:c"])
        XCTAssertTrue(controller.session?.discardedTrackIds.contains("netease:d") == true)
        XCTAssertTrue(controller.session?.discardedTrackIds.contains("netease:e") == true)

        controller.complete(radioTrack("c"), positionMs: 160_000, durationMs: 180_000)
        XCTAssertEqual(controller.session?.consecutiveEarlySkips, 0)
    }
}
