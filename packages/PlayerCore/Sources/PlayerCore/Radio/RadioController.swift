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
    public var reasons: [String: String] { Dictionary(session?.queuedRecommendations.map { ($0.track.id, $0.reason) } ?? [], uniquingKeysWith: { _, last in last }) }
    @ObservationIgnored private let engine: any RadioRecommending
    @ObservationIgnored private let clock: @Sendable () -> Int64
    @ObservationIgnored private var generation = UUID()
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
        _ = history.snapshot(now: clock())
        session = persistence.restoredSession(now: clock())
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
        generation = UUID(); session = nil; loading = false; active = false; needsStartupRefresh = false; activationRequested = false
        completedTrackId = nil; suppressedCompletionId = nil
        if let message { self.message = message }
        saved.save(session: nil, now: clock())
    }
    public func cancelPendingWork() {
        generation = UUID(); loading = false; session?.isLoadingMore = false; activationRequested = false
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
    public func skip(_ track: Track, positionMs: Int, durationMs: Int) {
        negative(track, type: RadioFeedback.skip(positionMs: positionMs, durationMs: durationMs), explicit: false)
    }
    public func dislike(_ track: Track) { negative(track, type: .strongNegative, explicit: true) }
    private func negative(_ track: Track, type: RadioFeedbackType, explicit: Bool) {
        if var session, active {
            guard !session.skippedTrackIds.contains(track.id) else { return }
            let event = RadioFeedbackEvent(track: track, type: type, now: clock())
            history.record(event, inRadio: true, now: clock())
            session.skippedTrackIds.insert(track.id); self.session = session
            if explicit { feedbackNotice = event }
        } else {
            guard ordinaryFeedbackId != track.id else { return }
            ordinaryFeedbackId = track.id
            history.record(RadioFeedbackEvent(track: track, type: type, now: clock()), inRadio: false, now: clock())
        }
        suppressedCompletionId = track.id
        if completedTrackId == track.id { completedTrackId = nil }
    }
    public func favorite(_ track: Track) {
        if var session, active {
            guard session.queuedRecommendations.contains(where: { $0.track.id == track.id }), !session.favoritedTrackIds.contains(track.id) else { return }
            history.record(RadioFeedbackEvent(track: track, type: .strongPositive, now: clock()), inRadio: true, now: clock())
            session.favoritedTrackIds.insert(track.id); session.statusLabel = "正在扩圈"; self.session = session
            message = "正在扩圈"
        } else {
            history.record(RadioFeedbackEvent(track: track, type: .strongPositive, now: clock()), inRadio: false, now: clock())
        }
    }
    public func complete(_ track: Track, positionMs: Int, durationMs: Int) {
        guard completedTrackId != track.id, suppressedCompletionId != track.id,
              let type = RadioFeedback.completion(positionMs: positionMs, durationMs: durationMs) else { return }
        history.record(RadioFeedbackEvent(track: track, type: type, now: clock()), inRadio: active, now: clock())
        completedTrackId = track.id
        if active { session?.playedTrackIds.insert(track.id) }
    }
    public func explicitReplay(_ track: Track) {
        guard history.exposures.contains(where: { $0.trackId == track.id }) || history.tasteProfile.tracks.contains(where: { $0.key == track.radioStableKey }) else { return }
        history.record(RadioFeedbackEvent(track: track, type: .replayPositive, now: clock()), inRadio: active, now: clock())
    }

    public func replay(_ track: Track, targetMs: Int, previousMs: Int) {
        guard active, completedTrackId == track.id, targetMs <= 5_000, targetMs < previousMs else { return }
        history.record(RadioFeedbackEvent(track: track, type: .replayPositive, now: clock()), inRadio: true, now: clock())
        completedTrackId = nil
    }
    public func markUnavailable(_ track: Track) {
        guard active else { return }
        session?.unavailableTrackIds.insert(track.id)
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
        generation = UUID(); let token = generation
        needsStartupRefresh = false
        activationRequested = activate
        loading = true; degraded = false; message = "正在准备电台中"
        let initial = RadioSession(recentSeedIds: history.recentSeedIds)
        do {
            let snapshot = history.snapshot(now: clock())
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

    public func refill(favorites: [Track], settings: RecommendationSettings, apiKey: String,
                       currentId: String?, force: Bool = false, waitingForTrack: Bool = false) async throws -> [RadioRecommendation] {
        guard active, var start = session, !loading, !favorites.isEmpty else { return [] }
        let remaining = start.remaining(currentId: currentId)
        guard force || (remaining <= 3 && clock() >= start.nextAutoRetryAtMs && start.lastAutoAppendRemainingCount != remaining) else { return [] }
        let token = generation
        if !force { start.lastAutoAppendRemainingCount = remaining }
        start.isLoadingMore = true; session = start; loading = true
        var planning = start; planning.isLoadingMore = false
        do {
            let result = try await engine.replenish(settings: settings, apiKey: apiKey, favorites: favorites,
                history: history.snapshot(now: clock()), session: planning, minimum: waitingForTrack ? 1 : 4, fastStart: false)
            try Task.checkCancellation()
            guard generation == token, var active = session, active.sessionId == start.sessionId else { return [] }
            history.recordSeeds(result.exposedSeedIds)
            active.playedTrackIds.formUnion(result.updatedSession.playedTrackIds)
            active.skippedTrackIds.formUnion(result.updatedSession.skippedTrackIds)
            active.unavailableTrackIds.formUnion(result.updatedSession.unavailableTrackIds)
            active.favoritedTrackIds.formUnion(result.updatedSession.favoritedTrackIds)
            let existingIds = Set(active.queuedRecommendations.map { $0.track.id })
            var seen = Set<String>()
            // Use the live current track, not the one captured before awaiting the network.
            let current = currentTrackId ?? currentId
            active.queuedRecommendations = (active.queuedRecommendations + result.appended).filter {
                let id = $0.track.id
                return seen.insert(id).inserted && !active.skippedTrackIds.contains(id) && !active.unavailableTrackIds.contains(id)
                    && (!active.playedTrackIds.contains(id) || id == current)
            }
            let queued = Set(active.queuedRecommendations.map { $0.track.id })
            let appended = result.appended.filter { queued.contains($0.track.id) && !existingIds.contains($0.track.id) }
            active.boundaryState = result.updatedSession.boundaryState; active.statusLabel = result.updatedSession.statusLabel
            active.isLoadingMore = false; active.lastAutoAppendRemainingCount = appended.isEmpty ? -1 : start.lastAutoAppendRemainingCount
            active.nextAutoRetryAtMs = appended.isEmpty ? clock() + 15_000 : 0
            active.consecutiveLowYieldCount = result.updatedSession.consecutiveLowYieldCount
            active.usedSeedIds = (active.usedSeedIds + result.updatedSession.usedSeedIds).orderedUnique
            active.recentSeedIds = result.updatedSession.recentSeedIds
            session = active; loading = false; degraded = appended.isEmpty
            message = appended.isEmpty ? "暂时没有更多歌曲" : active.statusLabel
            return appended
        } catch {
            if generation == token {
                loading = false; session?.isLoadingMore = false; session?.lastAutoAppendRemainingCount = -1
                session?.nextAutoRetryAtMs = clock() + 15_000; degraded = true; message = "暂时没有更多歌曲"
            }
            throw error
        }
    }
}
