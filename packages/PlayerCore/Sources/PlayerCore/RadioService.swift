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

/// 电台 v3 补歌流程（每轮最多 1 次模型调用）：
/// 1. 规划：此刻上下文（跨普通播放与电台最近收听、早跳、搜索、明确诉求）+ 本次电台反应；
/// 2. 召回：围绕此刻多路并行召回真实曲库歌曲；
/// 3. 本地约束与预排序：去掉近期听过/跳过/放不了/被排斥歌手，压缩到 ~40 首；
/// 4. DJ 模型：一次调用理解诉求并排出播放顺序（可补 ≤3/5 首池外歌，需搜索确认）；
/// 5. 组批：同批同歌手 ≤2 且不相邻；模型失败/超时/未配置时直接用本地排序。
/// 首播（fastStart）不等模型：本地排序立即给出前 2 首，随后由预取触发模型补歌。
public struct RadioService: RadioRecommending, Sendable {
    public static let minSafeAppend = 4
    public static let batchSize = 5
    public static let startBatch = 2
    private static let pickHeadroom = 3
    private static let maxRecentSeeds = 9

    private let music: any MusicServing
    private let retriever: RadioCandidateRetriever
    private let dj: (any RadioDj)?
    private let ranker: RadioCandidateRanker
    private let diagnostic: @Sendable (String) -> Void

    public init(
        music: any MusicServing = MusicService(),
        transport: any HTTPTransport = HTTPClient(requestTimeout: 12, resourceTimeout: 14),
        clock: @escaping @Sendable () -> Int64 = { RadioClock.nowMs },
        retriever: RadioCandidateRetriever? = nil,
        dj: (any RadioDj)? = nil,
        ranker: RadioCandidateRanker = RadioCandidateRanker(),
        diagnostic: @escaping @Sendable (String) -> Void = { _ in }
    ) {
        self.music = music
        let defaultAI = RadioAICandidates(music: music, transport: transport, clock: clock)
        self.retriever = retriever ?? RadioCandidateRetriever(
            music: music,
            similarSource: RadioSimilarCandidates(music: music, clock: clock),
            hotPool: defaultAI.hotPool,
            clock: clock,
            diagnostic: diagnostic
        )
        self.dj = dj ?? defaultAI
        self.ranker = ranker
        self.diagnostic = diagnostic
    }

    public init(
        music: any MusicServing,
        retriever: RadioCandidateRetriever,
        dj: (any RadioDj)?,
        ranker: RadioCandidateRanker = RadioCandidateRanker(),
        diagnostic: @escaping @Sendable (String) -> Void = { _ in }
    ) {
        self.music = music
        self.retriever = retriever
        self.dj = dj
        self.ranker = ranker
        self.diagnostic = diagnostic
    }

    public func replenish(
        settings: RecommendationSettings,
        apiKey: String,
        favorites: [Track],
        history: RadioHistorySnapshot,
        session: RadioSession,
        minimum: Int = 4,
        fastStart: Bool = false
    ) async throws -> RadioReplenishment {
        try Task.checkCancellation()
        let start = RadioClock.nowMs
        let request = RadioRules.plan(favorites: favorites, history: history, session: session, includeSessionExclusions: true)
        let context = request.context
        diagnostic("═══ replenish v3 START ═══ steer=\(context.steer?.label ?? "-"), boundary=\(request.boundaryState.rawValue), earlySkips=\(request.consecutiveEarlySkips), hotArtists=\(context.hotArtistKeys), rejected=\(request.rejectedArtistKeys), blocked=\(context.blockedKeys.count)")

        let pool = try await retriever.retrieve(settings: settings, apiKey: apiKey, request: request)
        try Task.checkCancellation()
        let ranked = ranker.rank(pool, request: request)
        diagnostic("  [召回] 原始 \(pool.count) 首 → 约束后 \(ranked.count) 首 (\(RadioClock.nowMs - start)ms)")

        let isFastStart = fastStart || minimum <= 1
        let targetBatch = isFastStart ? Self.startBatch : max(Self.batchSize, minimum)
        let existingQueue = session.queuedRecommendations
        let useModel = !isFastStart && dj != nil && settings.isComplete(apiKey: apiKey)

        var intent = ""
        var suggestionCount = ranked.count
        var aiRequests = 0
        let ordered: [(RadioRetrievedCandidate, String)]

        if useModel, let dj {
            aiRequests = 1
            let modelStart = RadioClock.nowMs
            do {
                let (result, picks) = try await pickWithModel(dj: dj, settings: settings, apiKey: apiKey, request: request, ranked: ranked, batchSize: targetBatch)
                intent = result.intent
                suggestionCount = result.picks.count
                diagnostic("  [DJ] intent=「\(result.intent)」 picks=\(result.picks.count) 有效=\(picks.count) (\(RadioClock.nowMs - modelStart)ms)")
                let pickedKeys = Set(picks.map { $0.0.baseKey.isEmpty ? $0.0.key : $0.0.baseKey })
                let remainder = ranked
                    .filter { !pickedKeys.contains($0.baseKey.isEmpty ? $0.key : $0.baseKey) }
                    .map { ($0, localReason(for: $0, request: request)) }
                ordered = picks + remainder
            } catch {
                try rethrowRadioCancellation(error)
                diagnostic("  [DJ] 失败，使用本地排序: \(error.localizedDescription) (\(RadioClock.nowMs - modelStart)ms)")
                ordered = ranked.map { ($0, localReason(for: $0, request: request)) }
            }
        } else {
            ordered = ranked.map { ($0, localReason(for: $0, request: request)) }
        }

        try Task.checkCancellation()
        var reasonsByKey: [String: String] = [:]
        for (candidate, reason) in ordered {
            let key = candidate.baseKey.isEmpty ? candidate.key : candidate.baseKey
            if reasonsByKey[key] == nil { reasonsByKey[key] = reason }
        }

        let selected = ranker.compose(ordered.map(\.0), existingQueue: existingQueue, maxCount: targetBatch)
        let appended = selected.map { candidate -> RadioRecommendation in
            let key = candidate.baseKey.isEmpty ? candidate.key : candidate.baseKey
            return RadioRecommendation(track: candidate.track, reason: reasonsByKey[key] ?? "")
        }

        for candidate in selected {
            diagnostic("  [入队] \(candidate.track.title) - \(candidate.track.artist) | score=\(String(format: "%.1f", candidate.score)), sources=\(candidate.sources.sorted().joined(separator: "/")), \(candidate.familiarity)")
        }

        let steer = context.steer
        let intentLabel = intent.isEmpty ? session.intentLabel : intent
        let statusLabel: String
        if !intent.isEmpty { statusLabel = intent }
        else if let steer { statusLabel = "按「\(steer.label)」挑选" }
        else if request.boundaryState == .recovering { statusLabel = "换个方向试试" }
        else if !session.intentLabel.isEmpty { statusLabel = session.intentLabel }
        else { statusLabel = request.boundaryState.label }

        let seedIds = request.favoriteSeeds.map(\.id)
        var updatedSession = session
        updatedSession.queuedRecommendations = existingQueue + appended
        updatedSession.boundaryState = request.boundaryState
        updatedSession.statusLabel = statusLabel
        updatedSession.intentLabel = intentLabel
        updatedSession.usedSeedIds = (session.usedSeedIds + seedIds).orderedUnique
        let previousSeeds = session.recentSeedIds.isEmpty ? session.usedSeedIds : session.recentSeedIds
        updatedSession.recentSeedIds = Array((previousSeeds.filter { !seedIds.contains($0) } + seedIds).suffix(Self.maxRecentSeeds))
        updatedSession.consecutiveLowYieldCount = appended.isEmpty ? session.consecutiveLowYieldCount + 1 : 0

        diagnostic("═══ replenish v3 END ═══ appended=\(appended.count), 总耗时 \(RadioClock.nowMs - start)ms")
        return RadioReplenishment(
            appended: appended,
            suggestionCount: suggestionCount,
            updatedSession: updatedSession,
            exposedSeedIds: seedIds,
            attempts: 1,
            aiRequests: aiRequests
        )
    }

    private func pickWithModel(
        dj: any RadioDj,
        settings: RecommendationSettings,
        apiKey: String,
        request: RadioRequest,
        ranked: [RadioRetrievedCandidate],
        batchSize: Int
    ) async throws -> (RadioDjResult, [(RadioRetrievedCandidate, String)]) {
        let shortlist = ranker.shortlist(ranked)
        let maxOutOfPool = RadioDjPrompt.maxOutOfPool(for: request)
        let system = RadioDjPrompt.system(batchSize: batchSize + Self.pickHeadroom, maxOutOfPool: maxOutOfPool)
        let user = RadioDjPrompt.user(request: request, shortlist: shortlist)
        diagnostic("  [DJ] 候选 \(shortlist.count) 首, prompt \(system.count + user.count) 字")
        let result = try await dj.pick(settings: settings, apiKey: apiKey, systemPrompt: system, userPrompt: user)
        try Task.checkCancellation()

        let outOfPool = Array(result.picks.filter(\.isOutOfPool).prefix(maxOutOfPool))
        let resolvedPairs = try await withThrowingTaskGroup(of: (RadioDjPick, Track?).self) { group in
            for pick in outOfPool {
                group.addTask {
                    do { return (pick, try await self.resolveOutOfPool(pick)) }
                    catch { try rethrowRadioCancellation(error); return (pick, nil) }
                }
            }
            var pairs: [(RadioDjPick, Track?)] = []
            for try await pair in group { pairs.append(pair) }
            return pairs
        }
        var resolved: [RadioDjPick: Track] = [:]
        for (pick, track) in resolvedPairs { if let track { resolved[pick] = track } }

        var seenKeys = Set<String>()
        var picks: [(RadioRetrievedCandidate, String)] = []
        for pick in result.picks {
            if pick.isOutOfPool {
                guard let track = resolved[pick] else { continue }
                let candidate = RadioRetrievedCandidate(track: track, sources: [RadioSources.model], familiarity: "模型补充")
                guard let valid = ranker.filter([candidate], request: request).first else { continue }
                let key = valid.baseKey.isEmpty ? valid.key : valid.baseKey
                if seenKeys.insert(key).inserted { picks.append((valid, pick.reason)) }
            } else {
                guard let index = RadioDjPrompt.candidateIndex(pick.candidateId), shortlist.indices.contains(index) else { continue }
                let item = shortlist[index]
                let key = item.baseKey.isEmpty ? item.key : item.baseKey
                if seenKeys.insert(key).inserted {
                    let reason = pick.reason.isEmpty ? localReason(for: item, request: request) : pick.reason
                    picks.append((item, reason))
                }
            }
        }
        return (result, picks)
    }

    private func resolveOutOfPool(_ pick: RadioDjPick) async throws -> Track? {
        guard let track = try await music.radioMatch(title: pick.title, artist: pick.artist) else { return nil }
        let wantedTitle = pick.title.baseTitleForMatch
        let gotTitle = track.title.baseTitleForMatch
        let titleMatches = !wantedTitle.isEmpty && (gotTitle == wantedTitle || gotTitle.hasPrefix(wantedTitle))
        let wantedArtist = radioPrimaryArtistKey(pick.artist).normalizedForMatch
        let artistMatches = wantedArtist.isEmpty || track.artist.normalizedForMatch.contains(wantedArtist)
        return (titleMatches && artistMatches) ? track : nil
    }

    private func localReason(for candidate: RadioRetrievedCandidate, request: RadioRequest) -> String {
        let steer = request.context.steer
        if candidate.sources.contains(RadioSources.steer), let steer { return "符合「\(steer.label)」" }
        if candidate.sources.contains(RadioSources.similar), !candidate.seedTitle.isEmpty { return "和《\(String(candidate.seedTitle.prefix(12)))》气质相近" }
        if candidate.sources.contains(RadioSources.sessionArtist) { return "你最近一直在听的歌手" }
        if candidate.sources.contains(RadioSources.search) { return "接着你最近的搜索" }
        if candidate.familiarity == "新歌手" { return "相邻风格的新声音" }
        if candidate.sources.contains(RadioSources.likedArtist) { return "你常听的歌手" }
        return "为你挑的下一首"
    }
}

private extension String {
    var baseTitleForMatch: String {
        let beforeParen = components(separatedBy: CharacterSet(charactersIn: "(（")).first ?? self
        return beforeParen.normalizedForMatch
    }
}

extension String { var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) } }

func rethrowRadioCancellation(_ error: Error) throws {
    if error is CancellationError { throw error }
    try Task.checkCancellation()
}
