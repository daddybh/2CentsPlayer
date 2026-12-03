import Foundation

/// 模型（DJ）的一次挑选结果：对用户此刻诉求的概括 + 按播放顺序排列的歌曲。
public struct RadioDjResult: Sendable {
    public var intent: String
    public var picks: [RadioDjPick]
    public init(intent: String, picks: [RadioDjPick]) {
        self.intent = intent
        self.picks = picks
    }
}

public struct RadioDjPick: Hashable, Sendable {
    public var candidateId: String
    public var title: String
    public var artist: String
    public var reason: String

    public init(candidateId: String = "", title: String = "", artist: String = "", reason: String = "") {
        self.candidateId = candidateId
        self.title = title
        self.artist = artist
        self.reason = reason
    }

    public var isOutOfPool: Bool { candidateId.trimmed.isEmpty }
}

public protocol RadioDj: Sendable {
    func pick(settings: RecommendationSettings, apiKey: String, systemPrompt: String, userPrompt: String) async throws -> RadioDjResult
}

/// v3 提示词：一次调用同时完成「理解诉求」与「挑歌排序」。
public enum RadioDjPrompt {
    public static let maxOutOfPool = 3
    public static let maxOutOfPoolWithSteer = 5

    public static func maxOutOfPool(for request: RadioRequest) -> Int {
        request.context.steer != nil ? maxOutOfPoolWithSteer : maxOutOfPool
    }

    public static func system(batchSize: Int, maxOutOfPool: Int = maxOutOfPool) -> String {
        """
        你是一位懂用户的私人电台 DJ。任务：先判断用户此刻想听什么，再从候选中挑出接下来最可能被完整听完的 \(batchSize) 首歌，按播放顺序排列。
        判断依据优先级：用户明确诉求 > 最近 3 小时的完整听完与早跳 > 最近搜索 > 长期口味 > 新鲜感。
        规则：
        1. 早跳（不到 30 秒就切）表示方向不对：避开同歌手、同风格，换一个用户长期口味内的方向。
        2. 完整听完、收藏、重播表示方向正确：延续风格与情绪，但不要只放同一位歌手；同一歌手最多 2 首且不相邻。
        3. 歌曲之间情绪和能量要顺滑衔接，不要从安静钢琴突然跳到劲爆舞曲。
        4. 在不偏离诉求的前提下，约三分之一给用户没听过的歌手（候选标注「新歌手」），用户要求熟悉时除外。
        5. 候选已排除近期听过、跳过和放不了的歌，优先从候选里选。最多补充 \(maxOutOfPool) 首候选外你确定真实存在的歌（准确歌名 + 主唱），不确定就不补。
        6. 不选翻唱、DJ 版、伴奏、片段，除非用户诉求就是这些。
        只输出 JSON，不要 Markdown：
        {"intent":"不超过14个字，概括用户此刻想听的","picks":[{"id":"c3","r":"不超过12个字的理由"},{"t":"歌名","a":"歌手","r":"理由"}]}
        """
    }

    public static func user(request: RadioRequest, shortlist: [RadioRetrievedCandidate]) -> String {
        let context = request.context
        let now = request.nowMs
        var lines: [String] = []
        lines.append("【长期口味】")
        let liked = request.tasteProfile.artists
            .filter { !$0.name.trimmed.isEmpty && $0.netScore > 0 }
            .sorted { $0.netScore > $1.netScore }
            .prefix(14)
            .map { ($0.name.components(separatedBy: CharacterSet(charactersIn: ",，")).first ?? $0.name).trimmed }
            .joined(separator: "、")
        lines.append("常听：\(liked.isEmpty ? "样本不足" : liked)")

        let disliked = request.tasteProfile.artists
            .filter { !$0.name.trimmed.isEmpty && $0.negativeScore > $0.positiveScore + 1 }
            .prefix(6)
            .map(\.name)
            .joined(separator: "、")
        if !disliked.isEmpty { lines.append("不太接受：\(disliked)") }

        if !request.favoriteSample.isEmpty {
            let favText = request.favoriteSample.prefix(12).map { "\($0.title)-\(String($0.artist.prefix(24)))" }.joined(separator: "；")
            lines.append("收藏样本：\(favText)")
        }
        lines.append("")

        lines.append("【用户明确诉求】")
        if let steer = context.steer {
            lines.append("\(steer.prompt)（\(ago(steer.setAtMs, now: now))设置，最高优先级）")
        } else {
            lines.append("无，请根据最近收听判断")
        }
        lines.append("")

        lines.append("【最近 3 小时】")
        let completions = context.recentCompletions.map { "\($0.title)-\(String($0.artist.prefix(24)))(\(ago($0.timestampMs, now: now)))" }.joined(separator: "；")
        lines.append("完整听完：\(completions.isEmpty ? "无" : completions)")
        let earlySkips = context.recentEarlySkips.map { "\($0.title)-\(String($0.artist.prefix(24)))" }.joined(separator: "；")
        lines.append("早跳：\(earlySkips.isEmpty ? "无" : earlySkips)")

        if !context.recentSearches.isEmpty {
            let searchText = context.recentSearches.map { query in
                if let time = context.searchTimes[query] { return "\(query)(\(ago(time, now: now)))" }
                return query
            }.joined(separator: "、")
            lines.append("最近搜索：\(searchText)")
        }

        if !request.rejectedArtistKeys.isEmpty {
            lines.append("当前排斥的歌手：\(request.rejectedArtistKeys.sorted().joined(separator: "、"))")
        }

        let skipSuffix = request.consecutiveEarlySkips >= 2 ? "，刚刚连续早跳 \(request.consecutiveEarlySkips) 首，必须换方向" : ""
        lines.append("本次电台：已播 \(request.sessionPlayedCount) 首\(skipSuffix)")
        lines.append("")

        lines.append("【候选】编号 歌名 - 歌手 | 来源 | 熟悉度")
        for (index, candidate) in shortlist.enumerated() {
            var line = "c\(index + 1) \(String(candidate.track.title.prefix(40))) - \(String(candidate.track.artist.prefix(30))) | "
            line += candidate.sources.sorted().map { RadioSources.label($0) }.joined(separator: "/")
            if !candidate.seedTitle.isEmpty { line += ":\(String(candidate.seedTitle.prefix(16)))" }
            line += " | \(candidate.familiarity)"
            lines.append(line)
        }
        return lines.joined(separator: "\n")
    }

    public static func parse(_ content: String) throws -> RadioDjResult {
        var normalized = content.trimmed
        if normalized.hasPrefix("```json") { normalized = String(normalized.dropFirst(7)).trimmed }
        else if normalized.hasPrefix("```") { normalized = String(normalized.dropFirst(3)).trimmed }
        if normalized.hasSuffix("```") { normalized = String(normalized.dropLast(3)).trimmed }

        guard let start = normalized.firstIndex(of: "{"), let end = normalized.lastIndex(of: "}"), start < end else {
            throw PlayerError.message("模型没有返回 JSON")
        }
        let root = try Requests.json(Data(normalized[start...end].utf8))
        let items: [[String: Any]]
        if root["picks"] is [Any] { items = root.objects("picks") }
        else if root["recommendations"] is [Any] { items = root.objects("recommendations") }
        else { throw PlayerError.message("模型返回缺少 picks") }

        let picks: [RadioDjPick] = items.compactMap { item in
            let idRaw = item.string("id").trimmed
            let id = idRaw.isEmpty ? item.string("candidateId").trimmed : idRaw
            let titleRaw = item.string("t").trimmed
            let title = titleRaw.isEmpty ? item.string("title").trimmed : titleRaw
            let artistRaw = item.string("a").trimmed
            let artist = artistRaw.isEmpty ? item.string("artist").trimmed : artistRaw
            let reasonRaw = item.string("r").trimmed
            let reason = String((reasonRaw.isEmpty ? item.string("reason").trimmed : reasonRaw).prefix(30))
            if id.isEmpty && (title.isEmpty || artist.isEmpty) { return nil }
            return RadioDjPick(candidateId: id, title: id.isEmpty ? title : "", artist: id.isEmpty ? artist : "", reason: reason)
        }

        let intent = String(root.string("intent").trimmed.prefix(20))
        return RadioDjResult(intent: intent, picks: picks)
    }

    public static func candidateIndex(_ id: String) -> Int? {
        var stripped = id.trimmed
        if stripped.hasPrefix("c") || stripped.hasPrefix("C") { stripped = String(stripped.dropFirst()) }
        guard let number = Int(stripped), number >= 1 else { return nil }
        return number - 1
    }

    private static func ago(_ timestampMs: Int64, now: Int64) -> String {
        let minutes = max(0, now - timestampMs) / 60_000
        if minutes < 1 { return "刚刚" }
        if minutes < 60 { return "\(minutes)分钟前" }
        return "\(minutes / 60)小时前"
    }
}
