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
        let profile = tasteLines(request.tasteProfile, now: now)
        func ids(_ values: Set<String>) -> String { values.isEmpty ? "none" : values.sorted().joined(separator: ", ") }
        let avoid = """
        Avoid track ids:
        \(ids(request.avoidTrackIds))

        Avoid normalized track keys:
        \(ids(request.avoidTrackKeys))

        Avoid artist keys:
        \(ids(request.avoidArtistKeys))
        """
        if pool.isEmpty {
            return [
                ["role": "system", "content": """
                你是一个探索电台候选生成助手。
                请返回候选歌曲并按桶位分配，目标为 \(targets)。
                必须只返回 JSON 对象，不要 Markdown，不要解释，不要代码块。
                JSON 格式必须为：
                {"recommendations":[{"title":"歌曲名","artist":"歌手名","reason":"一句中文推荐理由","bucket":"safe|adjacent|surprise"}]}
                规则：
                1. 如果用户消息包含【长期口味画像】，必须优先参考其中的长期偏好。
                2. 结合用户提供的种子和正负反馈进行推荐。
                3. 避开用户指定的 track ids 与 artist keys。
                4. reason 必须是简短中文，一句即可。
                """],
                ["role": "user", "content": """
                Favorite seeds:
                \(seeds.isEmpty ? "none" : seeds)

                \(profile)

                Positive track ids:
                \(ids(request.positiveTrackIds))

                Negative track ids:
                \(ids(request.negativeTrackIds))

                \(avoid)
                """]
            ]
        }
        let candidates = pool.map { candidate in
            var line = "\(candidate.id). \(candidate.track.title) - \(candidate.track.artist) | Track ID: \(candidate.track.id)"
            if !candidate.track.album.isEmpty { line += " | 专辑: \(candidate.track.album)" }
            return line + " | 来源: \(candidate.source)"
        }.joined(separator: "\n")
        return [
            ["role": "system", "content": """
            你是一个探索电台候选选择助手。
            现在你只能从候选集中选择结果，不能编造新歌，不能调用第二次工具。
            目标桶位为 \(targets)。
            候选集包含网易热门榜单歌曲（来源标注 netease-hot）与搜索候选，请从中挑选与用户长期口味最相似的歌曲。
            挑选时优先满足用户消息中【长期口味画像】的长期偏好，同时遵守负向信号。
            只返回 JSON：
            {"recommendations":[{"candidateId":"cand_1","reason":"一句中文理由","bucket":"safe|adjacent|surprise"}]}
            不要 Markdown，不要解释，不要代码块。
            """],
            ["role": "user", "content": """
            请根据收藏种子和偏好判断候选适合程度，而不是仅按搜索结果顺序选择。

            \(profile)

            Favorite seeds:
            \(seeds.isEmpty ? "none" : seeds)

            Positive artist keys:
            \(ids(request.positiveArtistKeys))

            Negative artist keys (降低优先级，不代表禁止):
            \(ids(request.negativeArtistKeys))

            Current exploration state: \(request.boundaryState.rawValue)
            safe 表示贴近种子，adjacent 表示相邻风格，surprise 表示有依据的新方向。

            下面是本地搜索与网易热榜返回的真实候选，请只从中挑选：
            \(candidates)

            \(avoid)
            """]
        ]
    }

    static func tasteLines(_ profile: TasteProfile, now: Int64) -> String {
        guard profile.artists.contains(where: { !$0.name.isEmpty }) || profile.tracks.contains(where: { !$0.title.isEmpty }) else {
            return "【长期口味画像】（暂无，样本不足）"
        }
        var lines = ["【长期口味画像】（基于该用户历史全部行为累计得出，越用越准）"]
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
            return root.objects("recommendations").compactMap { item in
                guard let track = byId[item.string("candidateId").trimmed] else { return nil }
                return RadioCandidate(title: track.title, artist: track.artist, reason: item.string("reason").trimmed,
                                      bucket: RadioBucket(rawValue: item.string("bucket").trimmed.lowercased()) ?? .safe, track: track)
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
