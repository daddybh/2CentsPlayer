import Foundation
import Observation

/// Platform-independent session lifecycle; AVPlayer/Media3 only report playback events.
@Observable @MainActor
public final class RadioController {
    public private(set) var history = RadioHistory()
    public private(set) var session: RadioSession?
    public private(set) var loading = false
    public private(set) var message = "从你喜欢的音乐出发，遇见下一首心动。"
    public private(set) var degraded = false
    public private(set) var feedbackNotice: RadioFeedbackEvent?
    public private(set) var active = false
    public private(set) var needsStartupRefresh = false
    public var steerLabel: String? { history.activeSteer(now: clock())?.label }
    public var reasons: [String: String] { Dictionary(session?.queuedRecommendations.map { ($0.track.id, $0.reason) } ?? [], uniquingKeysWith: { _, last in last }) }
    @ObservationIgnored private let engine: any RadioRecommending
    @ObservationIgnored private let clock: @Sendable () -> Int64
    @ObservationIgnored private var generation = UUID()
    @ObservationIgnored private var refillGeneration = UUID()
    @ObservationIgnored private var saved = RadioPersistence()
    @ObservationIgnored private var currentTrackId: String?
    @ObservationIgnored private var completedTrackId: String?
    @ObservationIgnored private var suppressedCompletionId: String?
    @ObservationIgnored private var ordinaryExposureId: String?
    @ObservationIgnored private var ordinaryFeedbackId: String?
    @ObservationIgnored private var preparedAtMs: Int64 = 0
    @ObservationIgnored private var activationRequested = false

    public init(engine: any RadioRecommending, clock: @escaping @Sendable () -> Int64 = { RadioClock.nowMs }) {
        self.engine = engine; self.clock = clock
    }
    public func restore(_ persistence: RadioPersistence) {
        saved = persistence; history = persistence.history
        let now = clock()
        _ = history.snapshot(now: now)
        session = persistence.restoredSession(now: now)
        active = session != nil
        needsStartupRefresh = persistence.isActive && session == nil
        loading = false
        if let session { message = session.statusLabel }
    }
    public func persistence() -> RadioPersistence {
        saved.history = history
        saved.save(session: session, now: clock())
        saved.isActive = active || needsStartupRefresh || activationRequested
        return saved
    }
    public func stop(message: String? = nil) {
        generation = UUID(); refillGeneration = UUID()
        session = nil; loading = false; active = false; needsStartupRefresh = false; activationRequested = false
        completedTrackId = nil; suppressedCompletionId = nil
        if let message { self.message = message }
        saved.save(session: nil, now: clock())
    }
    public func cancelPendingWork() {
        generation = UUID(); refillGeneration = UUID()
        loading = false; session?.isLoadingMore = false; activationRequested = false
        if !active { session = nil }
    }
    public func consumeStartupRefresh() { needsStartupRefresh = false }
    public func activatePrepared() -> [RadioRecommendation]? {
        guard !active, !loading, let session, !session.pending.isEmpty,
              clock() >= preparedAtMs, clock() - preparedAtMs <= 6 * 3_600_000 else { return nil }
        active = true; message = session.statusLabel
        return session.pending
    }
    public func enrich(_ track: Track) {
        guard let index = session?.queuedRecommendations.firstIndex(where: { $0.track.id == track.id }) else { return }
        let merged = session!.queuedRecommendations[index].track.mergingMetadata(from: track)
        session?.queuedRecommendations[index].track = merged
    }
    public func beginTrack(_ track: Track) {
        if currentTrackId != track.id {
            currentTrackId = track.id; suppressedCompletionId = nil; ordinaryFeedbackId = nil
        }
    }
    public func expose(_ track: Track) {
        beginTrack(track)
        if var session, active {
            guard !session.playedTrackIds.contains(track.id) else { return }
            session.playedTrackIds.insert(track.id); self.session = session
            history.expose(track, inRadio: true, now: clock())
        } else {
            guard ordinaryExposureId != track.id else { return }
            ordinaryExposureId = track.id
            history.expose(track, inRadio: false, now: clock())
        }
    }
    private var measuredTrackId: String?
    private var measuredPosition: Int64 = 0
    private var measuredTick: UInt64 = 0
    private var observedPlayedMs: Int64 = 0
    public func observeProgress(_ track: Track, positionMs: Int64, isPlaying: Bool) {
        let tick = DispatchTime.now().uptimeNanoseconds
        if measuredTrackId != track.id {
            measuredTrackId = track.id; measuredPosition = positionMs; observedPlayedMs = 0; measuredTick = tick
        }
        let delta = positionMs - measuredPosition
        let elapsed = Int64((tick - measuredTick) / 1_000_000)
        if isPlaying && delta > 0 && delta <= 5_000 && elapsed <= 5_000 { observedPlayedMs += min(delta, elapsed) }
        measuredPosition = positionMs; measuredTick = tick
    }
    public func skip(_ track: Track, positionMs: Int, durationMs: Int) {
        negative(track, type: RadioFeedback.skip(positionMs: positionMs, durationMs: durationMs), explicit: false, positionMs: positionMs, durationMs: durationMs)
    }
    public func dislike(_ track: Track) { negative(track, type: .strongNegative, explicit: true) }
    private func negative(_ track: Track, type: RadioFeedbackType, explicit: Bool, positionMs: Int? = nil, durationMs: Int? = nil) {
        let now = clock()
        let heardMs = measuredTrackId == track.id ? observedPlayedMs : nil
        if var session, active {
            guard !session.skippedTrackIds.contains(track.id) else { return }
            let event = RadioFeedbackEvent(track: track, type: type, now: now, positionMs: positionMs.map(Int64.init), durationMs: durationMs.map(Int64.init), observedPlayedMs: heardMs, origin: "recommendation")
            history.record(event, inRadio: true, now: now, positionMs: positionMs.map(Int64.init), durationMs: durationMs.map(Int64.init), observedPlayedMs: heardMs)
            let isEarlySkip = type == .strongNegative || Int64(positionMs ?? 0) < RadioListeningContextBuilder.earlySkipMs
            let artistKey = track.artist.radioArtistKey
            if isEarlySkip && !artistKey.isEmpty {
                let count = (session.earlySkipsByArtist[artistKey] ?? 0) + 1
                session.earlySkipsByArtist[artistKey] = count
                if count >= 2 { session.rejectedArtistKeys.insert(artistKey) }
            }
            session.skippedTrackIds.insert(track.id)
            session.consecutiveEarlySkips = isEarlySkip ? session.consecutiveEarlySkips + 1 : 0
            self.session = session
            if explicit { feedbackNotice = event }
        } else {
            guard ordinaryFeedbackId != track.id else { return }
            ordinaryFeedbackId = track.id
            let event = RadioFeedbackEvent(track: track, type: type, now: now, positionMs: positionMs.map(Int64.init), durationMs: durationMs.map(Int64.init), observedPlayedMs: heardMs, origin: "ordinary")
            history.record(event, inRadio: false, now: now, positionMs: positionMs.map(Int64.init), durationMs: durationMs.map(Int64.init), observedPlayedMs: heardMs)
        }
        suppressedCompletionId = track.id
        if completedTrackId == track.id { completedTrackId = nil }
    }

    public var shouldReplanAfterSkip: Bool {
        guard let session, active else { return false }
        return session.consecutiveEarlySkips >= 2 && session.consecutiveEarlySkips % 2 == 0
    }

    /// 设置收听诉求：返回是否发生诉求变更。
    @discardableResult
    public func updateSteer(label: String?, customText: String? = nil) -> Bool {
        let now = clock()
        let next: RadioSteer?
        if let customText, !customText.trimmed.isEmpty {
            next = RadioSteer.custom(customText, nowMs: now)
        } else if let label, !label.trimmed.isEmpty {
            next = RadioSteer.preset(label, nowMs: now) ?? RadioSteer.custom(label, nowMs: now)
        } else {
            next = nil
        }
        if next?.label == steerLabel && active { return false }
        history.saveSteer(next, now: now)
        return true
    }

    /// 换方向：只保留 `retainedIds`（当前歌曲及即将播放的一首），丢掉其余未播推荐并取消进行中的旧补歌。
    public func replan(retainedIds: Set<String>, statusLabel: String) {
        guard var current = session else { return }
        refillGeneration = UUID()
        let dropped = current.queuedRecommendations.map(\.track.id).filter { !retainedIds.contains($0) }
        current.queuedRecommendations = current.queuedRecommendations.filter { retainedIds.contains($0.track.id) }
        current.discardedTrackIds.formUnion(dropped)
        current.lastAutoAppendRemainingCount = -1
        current.nextAutoRetryAtMs = 0
        current.isLoadingMore = false
        current.statusLabel = statusLabel
        session = current
        loading = false
        degraded = false
        message = statusLabel
    }

    public func search(_ query: String) {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return }
        history.remember(kind: "search", subject: value, timestamp: clock(), now: clock())
    }
    public func favorite(_ track: Track) {
        let now = clock()
        if var session, active {
            guard !session.favoritedTrackIds.contains(track.id) else { return }
            history.record(RadioFeedbackEvent(track: track, type: .strongPositive, now: now, origin: "recommendation"), inRadio: true, now: now)
            session.favoritedTrackIds.insert(track.id)
            session.statusLabel = "正在扩圈"
            session.consecutiveEarlySkips = 0
            self.session = session
            message = "正在扩圈"
        } else {
            history.record(RadioFeedbackEvent(track: track, type: .strongPositive, now: now, origin: "ordinary"), inRadio: false, now: now)
        }
    }
    public func complete(_ track: Track, positionMs: Int, durationMs: Int) {
        guard completedTrackId != track.id, suppressedCompletionId != track.id,
              let type = RadioFeedback.completion(positionMs: positionMs, durationMs: durationMs) else { return }
        let now = clock()
        let heardMs = measuredTrackId == track.id ? observedPlayedMs : nil
        history.record(RadioFeedbackEvent(track: track, type: type, now: now, positionMs: Int64(positionMs), durationMs: Int64(durationMs), observedPlayedMs: heardMs, origin: active ? "recommendation" : "ordinary"), inRadio: active, now: now, positionMs: Int64(positionMs), durationMs: Int64(durationMs), observedPlayedMs: heardMs)
        completedTrackId = track.id
        if var current = session, active {
            current.playedTrackIds.insert(track.id)
            current.consecutiveEarlySkips = 0
            current.rejectedArtistKeys.remove(track.artist.radioArtistKey)
            session = current
        }
    }
    public func explicitReplay(_ track: Track) {
        guard history.exposures.contains(where: { $0.trackId == track.id })
            || history.ordinaryExposures.contains(where: { $0.trackId == track.id })
            || history.tasteProfile.tracks.contains(where: { $0.key == track.radioStableKey }) else { return }
        history.record(RadioFeedbackEvent(track: track, type: .replayPositive, now: clock(), origin: active ? "recommendation" : "ordinary"), inRadio: active, now: clock())
    }

    public func replay(_ track: Track, targetMs: Int, previousMs: Int) {
        guard active, completedTrackId == track.id, targetMs <= 5_000, targetMs < previousMs else { return }
        history.record(RadioFeedbackEvent(track: track, type: .replayPositive, now: clock(), origin: "recommendation"), inRadio: true, now: clock())
        completedTrackId = nil
    }
    public func markUnavailable(_ track: Track) {
        guard active else { return }
        session?.unavailableTrackIds.insert(track.id)
        session?.queuedRecommendations.removeAll { $0.track.id == track.id }
        history.recordUnplayable([track], now: clock())
        suppressedCompletionId = track.id
        if completedTrackId == track.id { completedTrackId = nil }
    }
    public func markAvailable(_ track: Track) { session?.unavailableTrackIds.remove(track.id) }
    @discardableResult public func undoDislike() -> Bool {
        guard let notice = feedbackNotice else { return false }
        defer { feedbackNotice = nil }
        guard history.undoDislike(trackId: notice.trackId, now: clock()) else { return false }
        session?.skippedTrackIds.remove(notice.trackId)
        return true
    }

    public func start(favorites: [Track], settings: RecommendationSettings, apiKey: String, activate: Bool = true) async throws -> [RadioRecommendation] {
        guard !loading else { return [] }
        guard !favorites.isEmpty else { throw PlayerError.message("先收藏几首喜欢的歌，再开始探索电台。") }
        generation = UUID(); refillGeneration = UUID()
        let token = generation
        needsStartupRefresh = false
        activationRequested = activate
        loading = true; degraded = false; message = "正在准备电台中"
        let now = clock()
        let initial = RadioSession(recentSeedIds: history.recentSeedIds, startedAtMs: now)
        do {
            let snapshot = history.snapshot(now: now)
            let result = try await engine.replenish(settings: settings, apiKey: apiKey, favorites: favorites,
                history: snapshot, session: initial, minimum: activate ? 1 : 4, fastStart: activate)
            try Task.checkCancellation()
            guard generation == token else { return [] }
            loading = false; activationRequested = false; history.recordSeeds(result.exposedSeedIds)
            guard !result.appended.isEmpty else {
                session = nil; active = false; degraded = true; message = "暂时没有更多歌曲"; return []
            }
            session = result.updatedSession; active = activate; preparedAtMs = clock()
            message = activate ? result.updatedSession.statusLabel : "电台已更新，点击开启探索"
            return result.appended
        } catch {
            if generation == token { loading = false; activationRequested = false; degraded = true; message = "暂时没有更多歌曲" }
            throw error
        }
    }

    public func canAutoRefill(currentId: String?) -> Bool {
        guard active, !loading, let session else { return false }
        let remaining = session.remaining(currentId: currentId)
        return remaining <= 3 && clock() >= session.nextAutoRetryAtMs && session.lastAutoAppendRemainingCount != remaining
    }

    public func refill(favorites: [Track], settings: RecommendationSettings, apiKey: String,
                       currentId: String?, force: Bool = false, waitingForTrack: Bool = false) async throws -> [RadioRecommendation] {
        guard active, var start = session, !loading, !favorites.isEmpty else { return [] }
        let remaining = start.remaining(currentId: currentId)
        guard force || (remaining <= 3 && clock() >= start.nextAutoRetryAtMs && start.lastAutoAppendRemainingCount != remaining) else { return [] }
        let token = generation
        let refillToken = refillGeneration
        if !force { start.lastAutoAppendRemainingCount = remaining }
        start.isLoadingMore = true; session = start; loading = true
        var planning = start; planning.isLoadingMore = false
        do {
            let result = try await engine.replenish(settings: settings, apiKey: apiKey, favorites: favorites,
                history: history.snapshot(now: clock()), session: planning, minimum: waitingForTrack ? 1 : 4, fastStart: false)
            try Task.checkCancellation()
            guard generation == token, refillGeneration == refillToken, var active = session, active.sessionId == start.sessionId else { return [] }
            history.recordSeeds(result.exposedSeedIds)
            active.playedTrackIds.formUnion(result.updatedSession.playedTrackIds)
            active.skippedTrackIds.formUnion(result.updatedSession.skippedTrackIds)
            active.unavailableTrackIds.formUnion(result.updatedSession.unavailableTrackIds)
            active.favoritedTrackIds.formUnion(result.updatedSession.favoritedTrackIds)
            let existingIds = Set(active.queuedRecommendations.map { $0.track.id })
            var seen = Set<String>()
            let current = currentTrackId ?? currentId
            active.queuedRecommendations = (active.queuedRecommendations + result.appended).filter {
                let id = $0.track.id
                return seen.insert(id).inserted && !active.skippedTrackIds.contains(id) && !active.unavailableTrackIds.contains(id)
                    && !active.discardedTrackIds.contains(id)
                    && (!active.playedTrackIds.contains(id) || id == current)
            }
            let queued = Set(active.queuedRecommendations.map { $0.track.id })
            let appended = result.appended.filter { queued.contains($0.track.id) && !existingIds.contains($0.track.id) }
            active.boundaryState = result.updatedSession.boundaryState
            active.statusLabel = result.updatedSession.statusLabel
            active.intentLabel = result.updatedSession.intentLabel
            active.isLoadingMore = false
            active.lastAutoAppendRemainingCount = -1
            active.nextAutoRetryAtMs = appended.isEmpty ? clock() + 15_000 : 0
            active.consecutiveLowYieldCount = result.updatedSession.consecutiveLowYieldCount
            active.usedSeedIds = (active.usedSeedIds + result.updatedSession.usedSeedIds).orderedUnique
            active.recentSeedIds = result.updatedSession.recentSeedIds
            session = active; loading = false; degraded = appended.isEmpty
            message = appended.isEmpty ? "暂时没有更多歌曲" : active.statusLabel
            return appended
        } catch {
            if generation == token && refillGeneration == refillToken {
                loading = false; session?.isLoadingMore = false; session?.lastAutoAppendRemainingCount = -1
                session?.nextAutoRetryAtMs = clock() + 15_000; degraded = true; message = "暂时没有更多歌曲"
            }
            throw error
        }
    }
}
