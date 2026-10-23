import Foundation

public struct RecommendationSettings: Codable, Equatable, Sendable {
    public var endpoint: String
    public var model: String
    public init(endpoint: String = "https://api.deepseek.com", model: String = "deepseek-chat") {
        self.endpoint = endpoint; self.model = model
    }
    public var isDeepSeek: Bool { endpoint.localizedCaseInsensitiveContains("deepseek") || model.localizedCaseInsensitiveContains("deepseek") }
    public func isComplete(apiKey: String) -> Bool { !endpoint.trimmed.isEmpty && !model.trimmed.isEmpty && !apiKey.trimmed.isEmpty }
    public func completionsURL() throws -> URL {
        guard var parts = URLComponents(string: endpoint.trimmed), parts.scheme == "https", parts.host != nil,
              parts.user == nil, parts.password == nil else { throw PlayerError.message("推荐服务需要有效的 HTTPS 地址") }
        var path = parts.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if !path.hasSuffix("chat/completions") { path += path.isEmpty ? "chat/completions" : "/chat/completions" }
        parts.path = "/" + path
        guard let url = parts.url else { throw PlayerError.message("推荐服务地址无效") }
        return url
    }
}

public protocol RadioCandidateSource: Sendable {
    func candidates(settings: RecommendationSettings, apiKey: String, request: RadioRequest) async throws -> [RadioCandidate]
}
public protocol RadioRecommending: Sendable {
    func replenish(settings: RecommendationSettings, apiKey: String, favorites: [Track], history: RadioHistorySnapshot,
                   session: RadioSession, minimum: Int, fastStart: Bool) async throws -> RadioReplenishment
}
public struct RadioReplenishment: Sendable {
    public var appended: [RadioRecommendation]
    public var suggestionCount: Int
    public var updatedSession: RadioSession
    public var exposedSeedIds: [String]
    public var attempts: Int
    public var aiRequests: Int
    public init(appended: [RadioRecommendation], suggestionCount: Int, updatedSession: RadioSession,
                exposedSeedIds: [String], attempts: Int, aiRequests: Int) {
        self.appended = appended; self.suggestionCount = suggestionCount; self.updatedSession = updatedSession
        self.exposedSeedIds = exposedSeedIds; self.attempts = attempts; self.aiRequests = aiRequests
    }
}

/// AI first, then up to two similarity rounds, identical to the active Android engine configuration.
public struct RadioService: RadioRecommending, Sendable {
    private let music: any MusicServing
    private let ai: any RadioCandidateSource
    private let fast: any RadioCandidateSource
    private let diagnostic: @Sendable (String) -> Void
    public init(music: any MusicServing = MusicService(), transport: any HTTPTransport = HTTPClient(requestTimeout: 30, resourceTimeout: 35),
                clock: @escaping @Sendable () -> Int64 = { RadioClock.nowMs },
                ai: (any RadioCandidateSource)? = nil, fast: (any RadioCandidateSource)? = nil,
                diagnostic: @escaping @Sendable (String) -> Void = { _ in }) {
        self.music = music
        self.ai = ai ?? RadioAICandidates(music: music, transport: transport, clock: clock)
        self.fast = fast ?? RadioSimilarCandidates(music: music, clock: clock)
        self.diagnostic = diagnostic
    }
    public func replenish(settings: RecommendationSettings, apiKey: String, favorites: [Track], history: RadioHistorySnapshot,
                          session: RadioSession, minimum: Int = 4, fastStart: Bool = false) async throws -> RadioReplenishment {
        var working = session
        var appended: [RadioRecommendation] = []
        var exposed: [String] = []
        var suggestionCount = 0, aiRequests = 0, attempts = 0
        let maxAppend = max(6, minimum)
        for attempt in 0..<3 {
            try Task.checkCancellation()
            attempts += 1
            var planning = working
            planning.queuedRecommendations += appended
            var request = RadioRules.plan(favorites: favorites, history: history, session: planning)
            if attempt > 0 { request.boundaryState = .recovering; request.waveTargets = RadioBoundary.recovering.targets }
            else if fastStart { request.waveTargets = RadioWaveTargets(safe: 1, adjacent: 1, surprise: 0); request.rawCandidateLimit = 4 }
            let seeds = request.favoriteSeeds.map(\.id)
            exposed = exposed.filter { !seeds.contains($0) } + seeds
            working.boundaryState = request.boundaryState; working.statusLabel = request.boundaryState.label
            working.usedSeedIds = (working.usedSeedIds + seeds).orderedUnique
            let previous = working.recentSeedIds.isEmpty ? session.usedSeedIds : working.recentSeedIds
            working.recentSeedIds = Array((previous.filter { !seeds.contains($0) } + seeds).suffix(9))
            let useAI = attempt == 0 && settings.isComplete(apiKey: apiKey)
            if useAI { aiRequests += 1 }
            let suggestions: [RadioCandidate]
            do { suggestions = try await (useAI ? ai : fast).candidates(settings: settings, apiKey: apiKey, request: request) }
            catch { try rethrowRadioCancellation(error); suggestions = [] }
            suggestionCount += suggestions.count
            try Task.checkCancellation()
            let matched = try await match(suggestions)
            let ranked = RadioRules.score(matched, request: request)
            let composed = RadioRules.compose(existing: working.queuedRecommendations + appended, candidates: ranked, boundary: working.boundaryState)
            let accepted = composed.prefix(max(0, maxAppend - appended.count))
            appended += accepted.map(\.recommendation)
            diagnostic("round=\(attempt + 1) source=\(useAI ? "ai" : "netease-simi") suggestions=\(suggestions.count) matched=\(matched.count) appended=\(accepted.count) state=\(working.boundaryState.rawValue)")
            if appended.count >= minimum { break }
            working.boundaryState = .recovering; working.statusLabel = RadioBoundary.recovering.label
            working.consecutiveLowYieldCount += 1
        }
        working.queuedRecommendations += appended
        try Task.checkCancellation()
        return RadioReplenishment(appended: appended, suggestionCount: suggestionCount, updatedSession: working,
                                  exposedSeedIds: exposed, attempts: attempts, aiRequests: aiRequests)
    }
    private func match(_ suggestions: [RadioCandidate]) async throws -> [RadioResolvedCandidate] {
        try await withThrowingTaskGroup(of: RadioResolvedCandidate?.self) { group in
            for (rank, suggestion) in suggestions.enumerated() {
                group.addTask {
                    do {
                        let resolved: Track?
                        if let track = suggestion.resolvedTrack { resolved = track }
                        else { resolved = try await music.radioMatch(title: suggestion.title, artist: suggestion.artist) }
                        guard let track = resolved else { return nil }
                        var candidate = RadioResolvedCandidate(track: track, reason: suggestion.reason, bucket: suggestion.bucket)
                        candidate.sourceRank = rank; candidate.matchedSeedIds = suggestion.matchedSeedIds
                        candidate.retrievalSources = suggestion.retrievalSources
                        return candidate
                    } catch { try rethrowRadioCancellation(error); return nil }
                }
            }
            var result: [RadioResolvedCandidate] = []
            for try await item in group { if let item { result.append(item) } }
            return result.sorted { $0.sourceRank < $1.sourceRank }
        }
    }
}

extension String { var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) } }

func rethrowRadioCancellation(_ error: Error) throws {
    if error is CancellationError { throw error }
    try Task.checkCancellation()
}
