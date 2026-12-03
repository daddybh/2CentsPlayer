import Foundation

/// The wording and fields mirror Android's active single-call candidate selection prompts.
enum RadioPrompts {
    static func messages(request: RadioRequest, pool: [RadioPoolItem], now: Int64) -> [[String: String]] {
        let targets = "safe=\(request.waveTargets.safe) adjacent=\(request.waveTargets.adjacent) surprise=\(request.waveTargets.surprise)"
        let seeds = request.favoriteSeeds.prefix(30).enumerated().map { index, track in
            var text = "\(index + 1). \(track.title.isEmpty ? "未知歌曲" : track.title) - \(track.artist.isEmpty ? "未知歌手" : track.artist)"
            if !track.album.isEmpty { text += " | 专辑: \(track.album)" }
            return text
        }.joined(separator: "\n")
        let profile = tasteLines(request.tasteProfile, now: now) + "\n" + (request.tasteProfile.memory?.prompt() ?? "")
        let session = "【本次收听反馈，优先于长期偏好】\n" + (request.sessionFeedback.isEmpty ? "暂无，请以种子为准" : request.sessionFeedback.map { "\($0.type.rawValue): \($0.title) - \($0.artist)" }.joined(separator: "\n")) + "\n普通切歌仅是歌曲级弱负向，不要由一次切歌推断不喜欢歌手。"

        func ids(_ values: Set<String>) -> String { values.isEmpty ? "none" : values.sorted().joined(separator: ", ") }
        let avoid = """
        Avoid track ids:
        \(ids(request.avoidTrackIds))

        Avoid normalized track keys:
        \(ids(request.avoidTrackKeys))

        Recent artist keys (仅轮换降权，不是禁止):
        \(ids(request.avoidArtistKeys))
        """
        if pool.isEmpty {
            return [
                ["role": "system", "content": """
                你是一个探索电台候选生成助手。
                熟悉歌曲和新歌都可推荐。结合喜爱、当前兴趣和疲劳分判断是否适合重听；近期播放不等于禁止。只严格遵守明确不喜欢、当前队列和不可播放歌曲约束。
                多样性是软目标。当前主动兴趣明确时可以连续同歌手，否则适度轮换；不得为了凑歌手数量牺牲相关性。
                请返回最多 \(request.rawCandidateLimit) 首真实候选歌曲，桶位比例参考 \(targets)。
                必须只返回 JSON 对象，不要 Markdown，不要解释，不要代码块。
                JSON 格式必须为：
                {"recommendations":[{"title":"歌曲名","artist":"歌手名","reason":"一句中文推荐理由","bucket":"safe|adjacent|surprise"}]}
                规则：
                1. 如果用户消息包含【长期口味画像】，仅在本次反馈不足时参考长期偏好。
                2. 结合用户提供的种子和正负反馈进行推荐。
                3. 避开用户指定的歌曲 ID 和歌曲标准化键；近期歌手只降权，不禁止。
                4. reason 必须是简短中文，一句即可。
                """],
                ["role": "user", "content": """
                Favorite seeds:
                \(seeds.isEmpty ? "none" : seeds)

                \(profile)

                \(session)

                Positive track ids:
                \(ids(request.positiveTrackIds))

                Negative track ids:
                \(ids(request.negativeTrackIds))

                \(avoid)
                """]
            ]
        }
        let selectionAvoid = "已由程序完整过滤 \(request.avoidTrackIds.count) 个明确约束/队列歌曲ID和 \(request.avoidTrackKeys.count) 个跨音源歌曲键；池外歌曲也会经过同样过滤。以下仅为排除示例，勿把缺席理解为可重播：\n" + request.avoidTrackKeys.sorted().prefix(20).joined(separator: ", ")
        let candidates = pool.map { candidate in
            var line = "\(candidate.id). \(candidate.track.title) - \(candidate.track.artist.prefix(120)) | Track ID: \(candidate.track.id)"
            if !candidate.track.album.isEmpty { line += " | 专辑: \(candidate.track.album)" }
            line += " | " + request.tasteProfile.preference(for: candidate.track, now: request.nowMs).prompt
            return line + " | 来源: \(candidate.source)"
        }.joined(separator: "\n")
        return [
            ["role": "system", "content": """
            你是一个探索电台候选选择助手。
                熟悉歌曲和新歌都可推荐。结合喜爱、当前兴趣和疲劳分判断是否适合重听；近期播放不等于禁止。只严格遵守明确不喜欢、当前队列和不可播放歌曲约束。
                多样性是软目标。当前主动兴趣明确时可以连续同歌手，否则适度轮换；不得为了凑歌手数量牺牲相关性。
            优先从真实候选集中选择。允许补充最多 4 首池外真实相邻歌曲，提供准确歌名与歌手，应用会搜索验证；不确定则不推荐。
            按相关性排序返回最多 \(request.rawCandidateLimit) 首备选，桶位比例参考 \(targets)。
            候选集包含网易热门榜单歌曲（来源标注 netease-hot）与搜索候选，请从中挑选适合本次收听的歌曲。
            优先级：明确不喜欢及排除约束 > 本次有效反馈 > 长期偏好 > 探索多样性。
            只返回 JSON：
            {"recommendations":[{"candidateId":"cand_1","reason":"一句中文理由","bucket":"safe|adjacent|surprise"}]}
            池外歌曲用 title 和 artist 替代 candidateId，保留 reason 和 bucket，混合排序。
            不要 Markdown，不要解释，不要代码块。
            """],
            ["role": "user", "content": """
            请根据收藏种子和偏好判断候选适合程度，而不是仅按搜索结果顺序选择。

            \(profile)

            \(session)

            Favorite seeds:
            \(seeds.isEmpty ? "none" : seeds)

            【近30天歌手反馈证据（普通跳过仅统计近7天）；不是永久黑名单】
            \(request.artistEvidence)
            长期喜欢与近期跳过可同时成立。按最近事件和不同歌曲数量判断今天是否听腻；不得把历史负向一概当作今天拒绝。
            当前时间 Unix 毫秒：\(now)。

            Current exploration state: \(request.boundaryState.rawValue)
            safe 表示贴近种子，adjacent 表示相邻风格，surprise 表示有依据的新方向。

            下面是真实候选，请优先从中挑选，池外补充遵守最多 4 首限制：
            \(candidates)

            \(selectionAvoid)
            """]
        ]
    }

    static func tasteLines(_ profile: TasteProfile, now: Int64) -> String {
        guard profile.artists.contains(where: { !$0.name.isEmpty }) || profile.tracks.contains(where: { !$0.title.isEmpty }) else {
            return "【长期口味画像】（暂无，样本不足）"
        }
        var lines = ["【长期口味画像】（基于保留的历史行为摘要，历史偏好不代表本次意图）"]
        for positive in [true, false] {
            let artists = profile.artists.filter { !$0.name.isEmpty && (positive ? $0.netScore > 0 : $0.netScore < 0) }.enumerated().sorted {
                if $0.element.netScore != $1.element.netScore { return positive ? $0.element.netScore > $1.element.netScore : $0.element.netScore < $1.element.netScore }
                if $0.element.lastUpdatedMs != $1.element.lastUpdatedMs { return $0.element.lastUpdatedMs > $1.element.lastUpdatedMs }
                return $0.offset < $1.offset
            }.prefix(12).map(\.element)
            if !artists.isEmpty {
                lines.append(positive ? "偏爱的歌手：" : "不太接受的歌手：")
                for artist in artists {
                    let score = positive ? "正向 \(artist.positiveScore)，播放 \(artist.playCount) 次" : "负向 \(artist.negativeScore)"
                    lines.append("- \(artist.name)（\(score)，\(relative(artist.lastUpdatedMs, now: now))）")
                }
            }
        }
        for positive in [true, false] {
            let tracks = profile.tracks.filter { !$0.title.isEmpty && $0.positive == positive }.enumerated().sorted {
                $0.element.lastUpdatedMs == $1.element.lastUpdatedMs ? $0.offset < $1.offset : $0.element.lastUpdatedMs > $1.element.lastUpdatedMs
            }.prefix(12).map(\.element)
            if !tracks.isEmpty {
                lines.append(positive ? "最近喜欢/听完的歌：" : "最近跳过的歌：")
                lines += tracks.map { "- \($0.title) - \($0.artist)（\(relative($0.lastUpdatedMs, now: now))）" }
            }
        }
        return lines.joined(separator: "\n")
    }
    private static func relative(_ timestamp: Int64, now: Int64) -> String {
        guard timestamp > 0 else { return "时间未知" }
        let elapsed = max(0, now - timestamp)
        if elapsed < 60_000 { return "刚刚" }
        if elapsed < 3_600_000 { return "\(elapsed / 60_000) 分钟前" }
        if elapsed < RadioClock.dayMs { return "\(elapsed / 3_600_000) 小时前" }
        return "\(elapsed / RadioClock.dayMs) 天前"
    }
}

enum RadioResponseParser {
    static func content(_ root: [String: Any]) throws -> String {
        guard let message = root.objects("choices").first?.object("message") else { throw PlayerError.message("AI 接口返回缺少 choices 字段") }
        if let string = message["content"] as? String { return string.trimmed }
        let chunks = message["content"] as? [Any] ?? []
        return chunks.map { chunk -> String in
            if let string = chunk as? String { return string }
            guard let object = chunk as? [String: Any] else { return "" }
            if let text = object["text"] as? String { return text }
            if let text = object["text"] as? [String: Any] { return text.string("value") }
            return object.string("content")
        }.joined().trimmed
    }
    static func parse(_ text: String, pool: [RadioPoolItem]) throws -> [RadioCandidate] {
        guard let start = text.firstIndex(of: "{"), let end = text.lastIndex(of: "}"), start < end else { throw PlayerError.message("AI 返回的推荐内容不是可解析的 JSON") }
        let root = try Requests.json(Data(text[start...end].utf8))
        var seen = Set<String>()
        if !pool.isEmpty {
            guard root["recommendations"] is [Any] else { throw PlayerError.message("AI 返回缺少 recommendations 字段") }
            let byId = Dictionary(uniqueKeysWithValues: pool.map { ($0.id, $0.track) })
            var discoveries = 0
            return root.objects("recommendations").compactMap { item in
                let bucket = RadioBucket(rawValue: item.string("bucket").trimmed.lowercased()) ?? .safe
                var candidate: RadioCandidate
                let id = item.string("candidateId").trimmed
                if !id.isEmpty {
                    guard let track = byId[id] else { return nil }
                    candidate = RadioCandidate(title: track.title, artist: track.artist, reason: item.string("reason"), bucket: bucket, track: track)
                } else {
                    let title = item.string("title").trimmed, artist = item.string("artist").trimmed
                    guard discoveries < 4, !title.isEmpty, !artist.isEmpty else { return nil }
                    discoveries += 1
                    candidate = RadioCandidate(title: title, artist: artist, reason: item.string("reason"), bucket: bucket)
                }
                guard seen.insert("\(candidate.title.normalizedForMatch)::\(candidate.artist.radioArtistKey)").inserted else { return nil }
                candidate.retrievalSources = ["deepseek-ranked"]
                return candidate
            }
        }
        let key = ["recommendations", "tracks", "songs"].first { root[$0] is [Any] }
        guard let key else { throw PlayerError.message("AI 返回缺少 recommendations 字段") }
        return root.objects(key).compactMap { item in
            let title = item.string("title").trimmed, artist = item.string("artist").trimmed
            guard !title.isEmpty, !artist.isEmpty, seen.insert("\(title.lowercased())::\(artist.lowercased())").inserted else { return nil }
            return RadioCandidate(title: title, artist: artist, reason: item.string("reason").trimmed,
                                  bucket: RadioBucket(rawValue: item.string("bucket").trimmed.lowercased()) ?? .safe)
        }
    }
}
