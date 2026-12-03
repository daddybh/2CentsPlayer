import Foundation

public protocol MusicServing: Sendable {
    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage
    func searchArtists(_ keyword: String) async throws -> [MusicArtist]
    func popularArtists() async throws -> [MusicArtist]
    func artistTracks(id: String) async throws -> [Track]
    func charts() async throws -> [MusicChart]
    func chartTracks(id: String) async throws -> [Track]
    func resolve(_ track: Track) async throws -> Track
    func lyrics(_ track: Track) async throws -> String
    func metadata(_ track: Track) async throws -> Track
    func similar(to track: Track) async throws -> [Track]
    func radioSearch(_ keyword: String, limitPerSource: Int) async throws -> [Track]
    func radioSimilar(to track: Track) async throws -> [Track]
    func radioChartTracks(id: String, limit: Int) async throws -> [Track]
    func radioMatch(title: String, artist: String) async throws -> Track?
}

public extension MusicServing {
    func searchArtists(_ keyword: String) async throws -> [MusicArtist] { [] }
    func popularArtists() async throws -> [MusicArtist] { throw PlayerError.message("歌手列表暂不可用") }
    func artistTracks(id: String) async throws -> [Track] { throw PlayerError.message("歌手歌曲暂不可用") }

    func metadata(_ track: Track) async throws -> Track { track }
    func radioSearch(_ keyword: String, limitPerSource: Int) async throws -> [Track] {
        let page = try await search(keyword, offsets: [:], sources: Set(TrackSource.allCases))
        return MusicService.merge(TrackSource.allCases.flatMap { source in page.tracks.filter { $0.source == source }.prefix(limitPerSource) })
    }
    func radioSimilar(to track: Track) async throws -> [Track] { try await similar(to: track) }
    func radioChartTracks(id: String, limit: Int) async throws -> [Track] { Array(try await chartTracks(id: id).prefix(limit)) }
    func radioMatch(title: String, artist: String) async throws -> Track? {
        let candidates = try await radioSearch("\(title) \(artist)", limitPerSource: 8)
        return candidates.max { MusicService.radioMatchScore($0, title: title, artist: artist) < MusicService.radioMatchScore($1, title: title, artist: artist) }
    }
}

public struct MusicService: MusicServing, Sendable {
    let transport: any HTTPTransport
    public init(transport: any HTTPTransport = HTTPClient()) { self.transport = transport }

    func json(_ url: String, query: [String: String] = [:], form: [String: String]? = nil) async throws -> [String: Any] {
        let result = try await Requests.json(transport.data(for: Requests.make(url, query: query, form: form)))
        if url.contains("music.163.com"), result.int("code") != 200 { throw PlayerError.message("网易云服务暂时不可用，请稍后重试") }
        return result
    }

    public func search(_ keyword: String, offsets: [TrackSource: Int] = [:],
                       sources: Set<TrackSource> = Set(TrackSource.allCases)) async throws -> SearchPage {
        let query = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return SearchPage(tracks: [], nextOffsets: offsets, hasMore: []) }
        var results: [TrackSource: [Track]] = [:]
        var warnings: [String] = []
        try await withThrowingTaskGroup(of: (TrackSource, [Track]?, String?).self) { group in
            for source in sources {
                group.addTask {
                    do { return (source, try await searchSource(source, keyword: query, offset: offsets[source] ?? 0), nil) }
                    catch is CancellationError { throw CancellationError() }
                    catch { try Task.checkCancellation(); return (source, nil, "\(source.label)暂时不可用") }
                }
            }
            for try await (source, tracks, warning) in group {
                if let tracks { results[source] = tracks }
                if let warning { warnings.append(warning) }
            }
        }
        if results.isEmpty && !sources.isEmpty { throw PlayerError.message("音乐搜索暂时不可用，请检查网络后重试") }
        var next = offsets
        var hasMore = Set<TrackSource>()
        for source in sources {
            if let tracks = results[source] {
                next[source] = (offsets[source] ?? 0) + tracks.count
                if tracks.count == 20 { hasMore.insert(source) }
            } else { hasMore.insert(source) } // Keep a failed source retryable at its original offset.
        }
        return SearchPage(tracks: Self.merge((results[.netease] ?? []) + (results[.kuwo] ?? [])),
                          nextOffsets: next, hasMore: hasMore, warnings: warnings.sorted())
    }

    func searchSource(_ source: TrackSource, keyword: String, offset: Int, limit: Int = 20) async throws -> [Track] {
        if source == .netease {
            let root = try await json("https://music.163.com/api/cloudsearch/pc", form: [
                "s": keyword, "type": "1", "limit": String(limit), "offset": String(offset)
            ])
            return root.object("result").objects("songs").compactMap(Self.neteaseTrack)
        }
        let root = try await json("https://www.kuwo.cn/search/searchMusicBykeyWord", query: [
            "vipver": "1", "client": "kt", "ft": "music", "cluster": "0", "strategy": "2012",
            "encoding": "utf8", "rformat": "json", "mobi": "1", "issubtitle": "1",
            "show_copyright_off": "1", "pn": String(offset / max(1, limit)), "rn": String(limit), "all": keyword
        ])
        guard root["abslist"] is [[String: Any]] || root.string("TOTAL") == "0" else {
            throw PlayerError.message("酷我搜索数据异常")
        }
        return root.objects("abslist").compactMap(Self.kuwoTrack)
    }

    public func searchArtists(_ keyword: String) async throws -> [MusicArtist] {
        let root = try await json("https://music.163.com/api/cloudsearch/pc", form: ["s": keyword.trimmed, "type": "100", "limit": "5", "offset": "0"])
        return root.object("result").objects("artists").compactMap { item in
            let id = item.string("id"), name = item.string("name").trimmed
            guard !id.isEmpty, !name.isEmpty else { return nil }
            return MusicArtist(id: id, name: name, coverUrl: item.string("img1v1Url").secureURL, rank: 0)
        }
    }

    public func popularArtists() async throws -> [MusicArtist] {
        let root = try await json("https://music.163.com/api/artist/top", query: ["limit": "100", "offset": "0"])
        guard root["artists"] is [[String: Any]] else { throw PlayerError.message("歌手列表返回不完整") }
        var seen = Set<String>()
        return root.objects("artists").enumerated().compactMap { index, item in
            let id = item.string("id"), name = item.string("name").trimmed
            guard item.int("id") > 0, !name.isEmpty, seen.insert(id).inserted else { return nil }
            let cover = item.string("img1v1Url").isEmpty ? item.string("picUrl") : item.string("img1v1Url")
            return MusicArtist(id: id, name: name, coverUrl: cover.secureURL, rank: index + 1)
        }
    }

    public func artistTracks(id: String) async throws -> [Track] {
        guard let numericID = Int64(id), numericID > 0 else { throw PlayerError.message("歌手 ID 无效") }
        let root = try await json("https://music.163.com/api/artist/\(numericID)")
        guard root["hotSongs"] is [[String: Any]] else { throw PlayerError.message("歌手歌曲返回不完整") }
        return root.objects("hotSongs").compactMap(Self.neteaseTrack)
    }

    public func charts() async throws -> [MusicChart] {
        let root = try await json("https://music.163.com/api/toplist/detail")
        return root.objects("list").compactMap { item in
            guard item.int("id") > 0, !item.string("name").isEmpty else { return nil }
            return MusicChart(id: item.string("id"), name: item.string("name"), coverUrl: item.string("coverImgUrl").secureURL,
                              description: item.string("description"), updateFrequency: item.string("updateFrequency"),
                              trackCount: item.int("trackCount"), category: .classify(name: item.string("name"), toplistType: item.string("ToplistType")))
        }
    }

    public func chartTracks(id: String) async throws -> [Track] {
        let root = try await json("https://music.163.com/api/v6/playlist/detail", query: ["id": id, "n": "100"])
        guard root["playlist"] is [String: Any] else { throw PlayerError.message("榜单详情返回不完整") }
        return root.object("playlist").objects("tracks").compactMap(Self.neteaseTrack)
    }

    public func similar(to track: Track) async throws -> [Track] {
        if track.source == .netease {
            do {
                let root = try await json("https://music.163.com/api/v1/discovery/simiSong", form: ["songid": track.sourceId])
                let tracks = root.objects("songs").compactMap(Self.neteaseTrack)
                if !tracks.isEmpty { return tracks }
            } catch { try Task.checkCancellation() }
        }
        return try await search(track.artist).tracks.filter { $0.id != track.id }
    }

    public func radioSearch(_ keyword: String, limitPerSource: Int) async throws -> [Track] {
        async let netease = searchSource(.netease, keyword: keyword, offset: 0, limit: limitPerSource)
        async let kuwo = searchSource(.kuwo, keyword: keyword, offset: 0, limit: limitPerSource)
        return Self.merge(try await netease + kuwo)
    }

    public func radioSimilar(to track: Track) async throws -> [Track] {
        guard track.source == .netease, !track.sourceId.isEmpty else { return [] }
        let root = try await json("https://music.163.com/api/v1/discovery/simiSong", form: ["songid": track.sourceId, "offset": "0", "limit": "20"])
        return Array(root.objects("songs").compactMap(Self.neteaseTrack).prefix(20))
    }

    public func radioChartTracks(id: String, limit: Int) async throws -> [Track] {
        let root = try await json("https://music.163.com/api/v6/playlist/detail", query: ["id": id, "n": String(limit)])
        return root.object("playlist").objects("tracks").compactMap(Self.neteaseTrack)
    }

    public func radioMatch(title: String, artist: String) async throws -> Track? {
        guard !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        let ranked = try await withThrowingTaskGroup(of: (Int, Track?).self) { group in
            for (rank, source) in TrackSource.allCases.enumerated() {
                group.addTask {
                    do {
                        var tracks = try await searchSource(source, keyword: [title, artist].filter { !$0.isEmpty }.joined(separator: " "), offset: 0, limit: 8)
                        if !artist.isEmpty { tracks += try await searchSource(source, keyword: title, offset: 0, limit: 8) }
                        let best = tracks.enumerated().max { a, b in
                            let aScore = Self.radioMatchScore(a.element, title: title, artist: artist)
                            let bScore = Self.radioMatchScore(b.element, title: title, artist: artist)
                            return aScore == bScore ? a.offset > b.offset : aScore < bScore
                        }?.element
                        return (rank, best)
                    } catch { try Task.checkCancellation(); return (rank, nil) }
                }
            }
            var results: [(Int, Track?)] = []
            for try await result in group { results.append(result) }
            return results.sorted { $0.0 < $1.0 }.compactMap(\.1)
        }
        return ranked.enumerated().max { a, b in
            let aScore = Self.radioMatchScore(a.element, title: title, artist: artist)
            let bScore = Self.radioMatchScore(b.element, title: title, artist: artist)
            return aScore == bScore ? a.offset > b.offset : aScore < bScore
        }?.element
    }

    public static func radioMatchScore(_ track: Track, title: String, artist: String) -> Int {
        let expectedTitle = title.normalizedForMatch, actualTitle = track.title.normalizedForMatch
        let expectedArtist = artist.normalizedForMatch, actualArtist = track.artist.normalizedForMatch
        var score = actualTitle == expectedTitle ? 120 : ((actualTitle.contains(expectedTitle) || expectedTitle.contains(actualTitle)) ? 75 : 0)
        if expectedArtist.isEmpty { score += 5 }
        else if actualArtist == expectedArtist { score += 85 }
        else if actualArtist.contains(expectedArtist) || expectedArtist.contains(actualArtist) { score += 50 }
        if track.durationMs > 60_000 { score += 10 }
        if !track.coverUrl.isEmpty { score += 5 }
        return score
    }

    public func resolve(_ track: Track) async throws -> Track {
        try Task.checkCancellation()
        if !track.audioUrl.isEmpty, Self.validStream(track.audioUrl) { return track }
        do { return try await resolveSource(track) }
        catch is CancellationError { throw CancellationError() }
        catch { try Task.checkCancellation() }
        let alternate: TrackSource = track.source == .netease ? .kuwo : .netease
        // Try the full credit first, then title-only. Multi-artist credits often
        // differ between catalogues; still require title AND artist compatibility.
        let queries = ["\(track.title) \(track.artist)".trimmed, track.title.trimmed].filter { !$0.isEmpty }.orderedUnique
        var attempted = Set<String>()
        for query in queries {
            let candidates: [Track]
            do { candidates = try await searchSource(alternate, keyword: query, offset: 0) }
            catch { try rethrowRadioCancellation(error); continue }
            for candidate in candidates.filter({ Self.matches($0, expected: track) }).prefix(2) where attempted.insert(candidate.id).inserted {
                do {
                    let resolved = try await resolveSource(candidate)
                    var copy = track
                    copy.audioUrl = resolved.audioUrl
                    if copy.coverUrl.isEmpty { copy.coverUrl = resolved.coverUrl }
                    if resolved.durationMs > 0 { copy.durationMs = resolved.durationMs }
                    return copy
                } catch { try rethrowRadioCancellation(error) }
            }
        }
        throw PlayerError.message("“\(track.title)”暂无可播放的完整音源，请尝试其他歌曲")
    }

    // Each provider may return a lower available tier; accept a complete stream immediately.
    static let preferredPlaybackLevels = ["lossless", "exhigh", "standard"]
    static let preferredKuwoFormats = ["format=flac&br=2000kflac", "format=mp3&br=320kmp3", "format=mp3"]

    func resolveSource(_ track: Track) async throws -> Track {
        if track.source == .netease { return try await resolveNetease(track) }
        for format in Self.preferredKuwoFormats {
            do {
                try Task.checkCancellation()
                let query = "user=0&corp=kuwo&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk&p2p=1&type=convert_url2&sig=0&\(format)&rid=\(track.sourceId)"
                let request = try Requests.make("http://mobi.kuwo.cn/mobi.s", query: ["f": "kuwo", "q": KuwoCrypto.encryptQuery(query)])
                let body = String(decoding: try await transport.data(for: request), as: UTF8.self)
                guard let line = body.components(separatedBy: .newlines).first(where: { $0.hasPrefix("url=") }) else { continue }
                let url = String(line.dropFirst(4)).trimmingCharacters(in: .whitespacesAndNewlines)
                guard Self.validStream(url) else { continue }
                var result = track; result.audioUrl = url
                return result
            } catch { try rethrowRadioCancellation(error); if error is URLError { break } }
        }
        throw PlayerError.message("酷我音源暂时不可用")
    }

    private func resolveNetease(_ track: Track) async throws -> Track {
        for level in Self.preferredPlaybackLevels {
            do { return try await resolveOfficialNetease(track, level: level) }
            catch { try rethrowRadioCancellation(error); if error is URLError { break } }
        }
        // Same provider order as Android: official → Cunyu → Cenguigui → alternate music source.
        for level in Self.preferredPlaybackLevels {
            do {
                let root = try await json("https://www.cunyuapi.top/163music_play", query: ["id": track.sourceId, "quality": level])
                let url = root.string("song_file_url")
                let time = Self.lyricDurationMs(root.string("lyric"))
                if Self.validStream(url), PlaybackQuality.accepts(catalogMs: track.durationMs, resolvedMs: time, isPreview: false) {
                    var result = track; result.audioUrl = url.secureURL
                    if time > 0 { result.durationMs = time }
                    return result
                }
                // Missing credentials will not improve by trying a lower quality.
                if root.string("error").contains("api_token") { break }
            } catch { try rethrowRadioCancellation(error); if error is URLError { break } }
        }
        for level in Self.preferredPlaybackLevels {
            do {
                let root = try await json("https://api-v2.cenguigui.cn/api/netease/music_v1.php", query: ["id": track.sourceId, "type": "json", "level": level])
                let item = root.object("data"), url = item.string("url")
                let parts = item.string("duration").split(separator: ":").compactMap { Int($0.trimmingCharacters(in: .whitespacesAndNewlines)) }
                let time: Int
                if parts.count == 3 { time = parts[0] * 3_600_000 + parts[1] * 60_000 + parts[2] * 1_000 }
                else if parts.count == 2 { time = parts[0] * 60_000 + parts[1] * 1_000 }
                else { time = (parts.first ?? 0) * 1_000 }
                if Self.validStream(url), PlaybackQuality.accepts(catalogMs: track.durationMs, resolvedMs: time, isPreview: false) {
                    var result = track; result.audioUrl = url.secureURL
                    if time > 0 { result.durationMs = time }
                    return result
                }
            } catch { try rethrowRadioCancellation(error); if error is URLError { break } }
        }
        throw PlayerError.message("网易云暂无可播放的完整音源")
    }

    private func resolveOfficialNetease(_ track: Track, level: String) async throws -> Track {
        let header: [String: String] = ["os": "pc", "appver": "2.7.1.198277", "osver": "", "deviceId": "pyncm!", "requestId": String(RadioClock.nowMs)]
        let headerJSON = String(decoding: try JSONSerialization.data(withJSONObject: header), as: UTF8.self)
        let identifier: Any = Int64(track.sourceId).map { $0 as Any } ?? track.sourceId
        let payload: [String: Any] = ["ids": [identifier], "level": level, "encodeType": "flac", "header": headerJSON]
        let data = try JSONSerialization.data(withJSONObject: payload, options: .sortedKeys)
        let params = try NeteaseCrypto.encrypt(path: "/api/song/enhance/player/url/v1", payload: String(decoding: data, as: UTF8.self))
        let root = try await json("https://interface3.music.163.com/eapi/song/enhance/player/url/v1", form: ["params": params])
        guard let item = root.objects("data").first,
              PlaybackQuality.accepts(catalogMs: track.durationMs, resolvedMs: item.int("time"), isPreview: item["freeTrialInfo"] is [String: Any]),
              Self.validStream(item.string("url")) else { throw PlayerError.message("音源不可用或仅提供试听") }
        var result = track; result.audioUrl = item.string("url").secureURL
        if item.int("time") > 0 { result.durationMs = item.int("time") }
        return result
    }

    private static func lyricDurationMs(_ lyric: String) -> Int {
        let regex = try! NSRegularExpression(pattern: #"\[(\d+):(\d{2})(?:\.(\d{1,3}))?\]"#)
        return regex.matches(in: lyric, range: NSRange(lyric.startIndex..., in: lyric)).map { match in
            func text(_ index: Int) -> String { Range(match.range(at: index), in: lyric).map { String(lyric[$0]) } ?? "" }
            return (Int(text(1)) ?? 0) * 60_000 + (Int(text(2)) ?? 0) * 1000 + (Int((text(3) + "000").prefix(3)) ?? 0)
        }.max() ?? 0
    }

    public func metadata(_ track: Track) async throws -> Track {
        guard track.needsMetadata else { return track }
        let matches = try await withThrowingTaskGroup(of: (Int, Track?).self) { group in
            let sources: [TrackSource] = [track.source, track.source == .netease ? .kuwo : .netease]
            for (rank, source) in sources.enumerated() {
                group.addTask {
                    do { return (rank, try await metadataMatch(track, source: source)) }
                    catch { try rethrowRadioCancellation(error); return (rank, nil) }
                }
            }
            var values: [(Int, Track?)] = []
            for try await value in group { values.append(value) }
            return values.sorted { $0.0 < $1.0 }.compactMap(\.1)
        }
        return matches.reduce(track) { $0.mergingMetadata(from: $1) }
    }

    private func metadataMatch(_ track: Track, source: TrackSource) async throws -> Track? {
        guard !track.title.trimmed.isEmpty else { return nil }
        let query = [track.title, track.artist].filter { !$0.trimmed.isEmpty }.joined(separator: " ")
        var candidates = try await searchSource(source, keyword: query, offset: 0, limit: 8)
        if !candidates.contains(where: { Self.matches($0, expected: track) }), !track.artist.trimmed.isEmpty {
            candidates += try await searchSource(source, keyword: track.title, offset: 0, limit: 8)
        }
        return candidates.filter { Self.matches($0, expected: track) }.enumerated().max { a, b in
            func completeness(_ track: Track) -> Int { (track.album.isEmpty ? 0 : 1) + (track.coverUrl.isEmpty ? 0 : 1) + (track.durationMs > 0 ? 1 : 0) }
            let left = completeness(a.element), right = completeness(b.element)
            return left == right ? a.offset > b.offset : left < right
        }?.element
    }

    public func lyrics(_ track: Track) async throws -> String {
        var firstError: Error?
        do {
            let raw = try await sourceLyrics(track)
            if !raw.trimmed.isEmpty { return raw }
        } catch { try rethrowRadioCancellation(error); firstError = error }
        do {
            let alternate: TrackSource = track.source == .netease ? .kuwo : .netease
            if let match = try await metadataMatch(track, source: alternate) {
                let raw = try await sourceLyrics(match)
                if !raw.trimmed.isEmpty { return raw }
            }
        } catch { try rethrowRadioCancellation(error); if firstError == nil { firstError = error } }
        if let firstError { throw firstError }
        return ""
    }

    private func sourceLyrics(_ track: Track) async throws -> String {
        if track.source == .netease {
            let root = try await json("https://music.163.com/api/song/lyric", query: ["id": track.sourceId, "lv": "1", "kv": "1", "tv": "-1"])
            return root.object("lrc").string("lyric")
        }
        let params = KuwoCrypto.lyricsParams(track.sourceId)
        let request = try Requests.make("http://newlyric.kuwo.cn/newlyric.lrc?\(params)")
        return try KuwoCrypto.decodeLyrics(await transport.data(for: request))
    }

    static func validStream(_ text: String) -> Bool {
        guard let url = URL(string: text), let host = url.host, !host.isEmpty else { return false }
        return url.scheme == "https" || url.scheme == "http"
    }

    public static func matches(_ candidate: Track, expected: Track) -> Bool {
        func artists(_ value: String) -> Set<String> {
            Set(value.components(separatedBy: CharacterSet(charactersIn: ",、/&"))
                .map(\.normalizedForMatch).filter { !$0.isEmpty })
        }
        return candidate.title.normalizedForMatch == expected.title.normalizedForMatch &&
            !artists(candidate.artist).isDisjoint(with: artists(expected.artist))
    }

    public static func merge(_ tracks: [Track]) -> [Track] {
        var seen = Set<String>()
        return tracks.filter { seen.insert($0.dedupeKey).inserted }
    }

    static func neteaseTrack(_ item: [String: Any]) -> Track? {
        guard !item.string("id").isEmpty, !item.string("name").isEmpty else { return nil }
        let album = item["al"] == nil ? item.object("album") : item.object("al")
        let artists = (item["ar"] == nil ? item.objects("artists") : item.objects("ar")).map { $0.string("name") }.filter { !$0.isEmpty }
        return Track(sourceId: item.string("id"), title: item.string("name"), artist: artists.isEmpty ? "未知艺术家" : artists.joined(separator: ", "),
                     album: album.string("name"), durationMs: item.int("dt") > 0 ? item.int("dt") : item.int("duration"), coverUrl: album.string("picUrl").secureURL)
    }

    static func kuwoTrack(_ item: [String: Any]) -> Track? {
        let id = (item.string("MUSICRID").isEmpty ? item.string("musicrid") : item.string("MUSICRID")).replacingOccurrences(of: "MUSIC_", with: "")
        let title = item.string("SONGNAME").isEmpty ? item.string("NAME") : item.string("SONGNAME")
        guard !id.isEmpty, !title.isEmpty else { return nil }
        let cover = item.string("hts_MVPIC").isEmpty ? item.string("MVPIC") : item.string("hts_MVPIC")
        return Track(source: .kuwo, sourceId: id, title: title, artist: item.string("ARTIST").isEmpty ? "未知艺术家" : item.string("ARTIST"),
                     album: item.string("ALBUM"), durationMs: item.int("DURATION") * 1000, coverUrl: validStream(cover) ? cover.secureURL : "")
    }
}
