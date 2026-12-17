// Isolated simulator-only executable, compiled by scripts/ios-smoke.sh.
// This file is intentionally outside the shipping app and Xcode's production targets.
import SwiftUI
import AVFoundation
import Darwin
import PlayerCore

@main
struct FunctionalSmokeApp: App {
    @State private var summary = "正在验证播放器…"
    var body: some Scene {
        WindowGroup {
            VStack(spacing: 20) {
                Image(systemName: "waveform").font(.largeTitle)
                Text(summary).multilineTextAlignment(.center)
            }.padding().task {
                let results = await FunctionalSmokeSuite().run()
                summary = "\(results.filter { $0.passed }.count) / \(results.count) 功能检查通过"
                let report = SmokeReport(results: results)
                let directory = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
                do {
                    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
                    try JSONEncoder().encode(report).write(to: directory.appendingPathComponent("functional-smoke-\(ProcessInfo.processInfo.environment["TWOCENTS_SMOKE_RUN"] ?? "local").json"), options: .atomic)
                } catch { summary = "报告写入失败：\(error)" }
            }
        }
    }
}

struct SmokeResult: Codable { let name: String; let passed: Bool; let detail: String }
struct SmokeReport: Codable { let results: [SmokeResult] }
struct SmokeFailure: Error, CustomStringConvertible { let description: String }

actor SmokeMusic: MusicServing {
    let fullURL: URL
    let shortURL: URL
    private var failures: Set<String> = []
    private var delays: [String: UInt64] = [:]
    private var stalledURL: String?
    private(set) var resolves: [String: Int] = [:]
    private(set) var lyricLoads: [String: Int] = [:]
    init() throws {
        fullURL = try Self.wave(seconds: 180, name: "functional-full.wav")
        shortURL = try Self.wave(seconds: 8, name: "functional-short.wav")
    }
    func configure(failures: Set<String> = [], delays: [String: UInt64] = [:], stalledURL: String? = nil) {
        self.failures = failures; self.delays = delays; self.stalledURL = stalledURL
    }
    func resolve(_ track: Track) async throws -> Track {
        resolves[track.sourceId, default: 0] += 1
        try await Task.sleep(nanoseconds: delays[track.sourceId] ?? 20_000_000)
        if failures.contains(track.sourceId) { throw SmokeFailure(description: "Test provider unavailable") }
        var result = track
        if track.sourceId == "flaky" && resolves[track.sourceId] == 1 {
            result.audioUrl = fullURL.deletingLastPathComponent().appendingPathComponent("missing-\(UUID()).wav").absoluteString
        } else if track.sourceId == "stalled" && resolves[track.sourceId] == 1, let stalledURL {
            result.audioUrl = stalledURL
        } else { result.audioUrl = (track.sourceId == "short" ? shortURL : fullURL).absoluteString }
        return result
    }
    func metadata(_ track: Track) async throws -> Track {
        var result = track; result.album = "补全专辑"; result.coverUrl = "file:///tmp/smoke-cover.png"
        if result.durationMs <= 0 { result.durationMs = 180_000 }
        return result
    }
    func lyrics(_ track: Track) async throws -> String {
        lyricLoads[track.sourceId, default: 0] += 1
        return "[00:00.00]作词：测试作者\n[00:01.00]第一句\n[00:10.00]第二句"
    }
    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage { SearchPage(tracks: [], nextOffsets: [:], hasMore: []) }
    func charts() async throws -> [MusicChart] { [] }
    func chartTracks(id: String) async throws -> [Track] { [] }
    func similar(to track: Track) async throws -> [Track] { [] }

    private static func wave(seconds: Int, name: String) throws -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(name)
        if FileManager.default.fileExists(atPath: url.path) { return url }
        let count = seconds * 8000
        var data = Data()
        func text(_ value: String) { data.append(contentsOf: value.utf8) }
        func u32(_ value: UInt32) { var value = value.littleEndian; withUnsafeBytes(of: &value) { data.append(contentsOf: $0) } }
        func u16(_ value: UInt16) { var value = value.littleEndian; withUnsafeBytes(of: &value) { data.append(contentsOf: $0) } }
        text("RIFF"); u32(UInt32(36 + count * 2)); text("WAVEfmt "); u32(16)
        u16(1); u16(1); u32(8000); u32(16000); u16(2); u16(16); text("data"); u32(UInt32(count * 2))
        data.append(Data(count: count * 2)) // Silence: the smoke test never emits sound.
        try data.write(to: url, options: .atomic)
        return url
    }
}

actor SmokeRecommendations: RadioRecommending {
    let initialIds: [String]
    let delay: UInt64
    private(set) var models: [String] = []
    init(ids: [String] = ["a", "b", "c", "d", "e", "f"], delay: UInt64 = 30_000_000) { initialIds = ids; self.delay = delay }
    func replenish(settings: RecommendationSettings, apiKey: String, favorites: [Track], history: RadioHistorySnapshot,
                   session: RadioSession, minimum: Int, fastStart: Bool) async throws -> RadioReplenishment {
        models.append(settings.model)
        try await Task.sleep(nanoseconds: delay)
        let items = session.queuedRecommendations.isEmpty ? initialIds.map { RadioRecommendation(track: smokeTrack($0), reason: "测试推荐") } : []
        var updated = session; updated.queuedRecommendations += items
        return RadioReplenishment(appended: items, suggestionCount: items.count, updatedSession: updated, exposedSeedIds: favorites.map(\.id), attempts: 1, aiRequests: 0)
    }
}

actor ControlledSmokeRecommendations: RadioRecommending {
    private var calls = 0
    private var waiters: [Int: CheckedContinuation<Void, Never>] = [:]
    private var responses: [Int: CheckedContinuation<Result<[String], Error>, Never>] = [:]
    func replenish(settings: RecommendationSettings, apiKey: String, favorites: [Track], history: RadioHistorySnapshot,
                   session: RadioSession, minimum: Int, fastStart: Bool) async throws -> RadioReplenishment {
        calls += 1
        let index = calls
        waiters.removeValue(forKey: index)?.resume()
        let result: Result<[String], Error> = await withCheckedContinuation { responses[index] = $0 }
        let ids = try result.get()
        let items = ids.map { RadioRecommendation(track: smokeTrack($0), reason: "测试推荐") }
        var updated = session; updated.queuedRecommendations += items
        return RadioReplenishment(appended: items, suggestionCount: items.count, updatedSession: updated, exposedSeedIds: favorites.map(\.id), attempts: 1, aiRequests: 0)
    }
    func callCount() -> Int { calls }
    func waitForCall(_ index: Int) async throws {
        if calls >= index { return }
        await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
            if calls >= index { c.resume() } else { waiters[index] = c }
        }
    }
    func finish(_ index: Int, ids: [String]) {
        responses.removeValue(forKey: index)?.resume(returning: .success(ids))
    }
    func fail(_ index: Int, message: String) {
        responses.removeValue(forKey: index)?.resume(returning: .failure(SmokeFailure(description: message)))
    }
}

final class HangingHTTPServer {
    private var fd: Int32
    let port: UInt16
    var urlString: String { "http://127.0.0.1:\(port)/stalled.mp3" }
    init() throws {
        let sock = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard sock >= 0 else { throw SmokeFailure(description: "socket() failed") }
        var yes: Int32 = 1
        setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr = in_addr(s_addr: inet_addr("127.0.0.1"))
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(sock, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0, Darwin.listen(sock, 4) == 0 else {
            Darwin.close(sock)
            throw SmokeFailure(description: "bind/listen failed")
        }
        var boundAddr = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let named = withUnsafeMutablePointer(to: &boundAddr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.getsockname(sock, $0, &len)
            }
        }
        guard named == 0 else {
            Darwin.close(sock)
            throw SmokeFailure(description: "getsockname failed")
        }
        fd = sock
        port = UInt16(bigEndian: boundAddr.sin_port)
    }
    func close() {
        if fd >= 0 { Darwin.close(fd); fd = -1 }
    }
    deinit { close() }
}

func smokeTrack(_ id: String) -> Track { Track(sourceId: id, title: "歌曲 \(id)", artist: "歌手 \(id)", durationMs: 180_000) }

@MainActor
final class FunctionalSmokeSuite {
    private var results: [SmokeResult] = []
    private var testKeys: [KeychainStore] = []
    func run() async -> [SmokeResult] {
        await check("预解析复用、元数据补全、歌词缓存与独立刷新") { try await self.testPreparation() }
        await check("快速切歌、暂停与迟到请求") { try await self.testRapidSelection() }
        await check("失效链接自动重试与手动重试刷新缓存") { try await self.testExpiredStream() }
        await check("电台三首窗口跳过不可播歌曲") { try await self.testUnavailableWindow() }
        await check("真实 AVPlayer 时长识别并跳过异常片段") { try await self.testShortAudio() }
        await check("关闭电台保留当前曲且不中断当前 AVPlayerItem") { try await self.testStopRadio() }
        await check("保存设置刷新候选且不打断普通播放") { try await self.testSaveSettings() }
        await check("设置变更取消旧请求，暂停不会被新电台覆盖") { try await self.testSettingsWhileLoading() }
        await check("过期电台自动重建，有效缓存暂停恢复") { try await self.testRestore() }
        await check("收藏随机播放保持完整歌曲集合") { try await self.testShuffle() }
        await check("队尾遭遇空自动补歌时强制补歌并续播") { try await self.testEndOfQueueDuringEmptyAutoRefill() }
        await check("播放卡顿或缓冲超时自动恢复") { try await self.testMidSongStallRecovery() }
        await check("首播不等待慢速备选轨道") { try await self.testForegroundDoesNotWaitForSlowBackup() }
        for key in testKeys { try? key.save("") }
        return results
    }
    private func check(_ name: String, _ body: () async throws -> Void) async {
        do { try await body(); results.append(SmokeResult(name: name, passed: true, detail: "passed")) }
        catch { results.append(SmokeResult(name: name, passed: false, detail: String(describing: error))) }
    }
    private func require(_ condition: Bool, _ message: String) throws { if !condition { throw SmokeFailure(description: message) } }
    private func eventually(_ description: String, _ predicate: () async -> Bool) async throws {
        for _ in 0..<200 { if await predicate() { return }; try await Task.sleep(for: .milliseconds(30)) }
        throw SmokeFailure(description: "等待超时：\(description)")
    }
    private func environment(music: SmokeMusic, engine: any RadioRecommending = SmokeRecommendations(), snapshot: LibrarySnapshot? = nil,
                             stallTimeout: Duration = .seconds(12), recoveryDelay: Duration = .milliseconds(800),
                             refillRetryDelay: Duration = .seconds(2)) throws -> (PlayerStore, AVPlayer) {
        let id = UUID().uuidString
        let storage = LibraryStore(url: FileManager.default.temporaryDirectory.appendingPathComponent("smoke-\(id)/library.json"))
        if let snapshot { try storage.save(snapshot) }
        let av = AVPlayer(); av.volume = 0
        let keychain = KeychainStore(service: "com.twocents.smoke.\(id)")
        testKeys.append(keychain)
        let store = PlayerStore(music: music, storage: storage, keychain: keychain,
            defaults: UserDefaults(suiteName: "com.twocents.smoke.\(id)")!, player: av, systemIntegration: false, recommender: engine,
            stallTimeout: stallTimeout, recoveryDelay: recoveryDelay, refillRetryDelay: refillRetryDelay)
        return (store, av)
    }
    private func clean(_ store: PlayerStore) { store.pause(); store.stopRadio() }

    private func testPreparation() async throws {
        let music = try SmokeMusic(), (store, av) = try environment(music: music)
        defer { clean(store) }
        let tracks = [smokeTrack("a"), smokeTrack("b"), smokeTrack("c")]
        store.play(tracks, startingAt: tracks[0]); store.pause()
        try await eventually("当前曲与下一曲准备") { let count = await music.resolves["b"]; return av.currentItem?.status == .readyToPlay && count == 1 }
        try await eventually("歌词与资料") { !store.lyricsLoading && store.current?.album == "补全专辑" }
        try require(store.lyricCredits.first?.role == "作词" && store.lyricLines.count == 2, "歌词人员或正文未分离")
        let item = av.currentItem
        store.loadLyrics(force: true)
        try await eventually("独立歌词刷新") { let count = await music.lyricLoads["a"]; return !store.lyricsLoading && count == 2 }
        try require(av.currentItem === item && !store.wantsPlayback, "歌词刷新改变了播放项或暂停意图")
        store.next(); store.pause()
        try await eventually("下一曲") { store.current?.sourceId == "b" && av.currentItem?.status == .readyToPlay }
        let count = await music.resolves["b"]
        try require(count == 1, "切歌没有复用预解析音源")
        store.previous(); store.pause()
        try await eventually("缓存歌词") { store.current?.sourceId == "a" && !store.lyricsLoading }
        let lyricCount = await music.lyricLoads["a"]
        try require(lyricCount == 2, "返回歌曲时未使用歌词缓存")
    }
    private func testRapidSelection() async throws {
        let music = try SmokeMusic(); await music.configure(delays: ["a": 400_000_000, "b": 30_000_000])
        let (store, av) = try environment(music: music); defer { clean(store) }
        let tracks = [smokeTrack("a"), smokeTrack("b")]
        store.play(tracks, startingAt: tracks[0])
        try await Task.sleep(for: .milliseconds(30))
        store.next(); store.pause()
        store.seek(42)
        try await eventually("快速切歌完成") { av.currentItem?.status == .readyToPlay && store.current?.sourceId == "b" }
        try await eventually("缓冲期间的进度跳转") { av.currentTime().seconds >= 41.5 }
        try await Task.sleep(for: .milliseconds(500))
        try require(!store.wantsPlayback && !store.isPlaying && store.current?.sourceId == "b", "旧请求恢复了播放或覆盖歌曲")
    }
    private func testUnavailableWindow() async throws {
        let music = try SmokeMusic(); await music.configure(failures: ["bad"])
        let engine = SmokeRecommendations(ids: ["bad", "b", "c", "d", "e", "f"])
        let (store, av) = try environment(music: music, engine: engine); defer { clean(store) }
        store.toggleFavorite(smokeTrack("seed")); store.startRadio()
        try await eventually("首播窗口选择第二首") { store.current?.sourceId == "b" && av.currentItem?.status == .readyToPlay }
        try require(store.radio.session?.unavailableTrackIds.contains("netease:bad") == true, "未标记不可播歌曲")
    }
    private func testExpiredStream() async throws {
        let music = try SmokeMusic(), (store, av) = try environment(music: music); defer { clean(store) }
        let track = smokeTrack("flaky")
        store.play([track], startingAt: track); store.pause()
        try await eventually("自动刷新失效链接") { let count = await music.resolves["flaky"]; return count == 2 && av.currentItem?.status == .readyToPlay }
        try require(!store.wantsPlayback, "自动恢复覆盖了暂停状态")
        store.retryPlayback(); store.pause()
        try await eventually("手动重试强制刷新") { let count = await music.resolves["flaky"]; return count == 3 && av.currentItem?.status == .readyToPlay }
    }
    private func testShortAudio() async throws {
        let music = try SmokeMusic(), engine = SmokeRecommendations(ids: ["short", "b", "c", "d", "e", "f"])
        let (store, av) = try environment(music: music, engine: engine); defer { clean(store) }
        store.toggleFavorite(smokeTrack("seed")); store.startRadio()
        try await eventually("跳过实际 8 秒音频") { store.current?.sourceId == "b" && av.currentItem?.status == .readyToPlay }
        try require(store.radio.session?.unavailableTrackIds.contains("netease:short") == true, "实际短片段未标记")
        try require(!store.radio.history.events.contains { $0.trackId == "netease:short" }, "音源故障污染了用户口味")
    }
    private func testStopRadio() async throws {
        let music = try SmokeMusic(), (store, av) = try environment(music: music); defer { clean(store) }
        store.toggleFavorite(smokeTrack("seed")); store.startRadio()
        try await eventually("电台可播") { store.radioActive && av.currentItem?.status == .readyToPlay }
        store.pause()
        let item = av.currentItem, id = store.current?.id
        store.stopRadio()
        try await Task.sleep(for: .milliseconds(250))
        try require(!store.radioActive && store.queue.tracks.count == 1 && store.current?.id == id, "退出电台未收拢当前曲")
        try require(av.currentItem === item && !store.wantsPlayback, "退出电台重建或恢复了播放器")
    }
    private func testSaveSettings() async throws {
        let music = try SmokeMusic(), engine = SmokeRecommendations()
        let (store, av) = try environment(music: music, engine: engine); defer { clean(store) }
        let track = smokeTrack("ordinary"); store.toggleFavorite(track); store.play([track], startingAt: track); store.pause()
        try await eventually("普通播放准备") { av.currentItem?.status == .readyToPlay }
        let item = av.currentItem
        try store.saveSettings(RecommendationSettings(model: "new-model"), apiKey: "smoke-key")
        let storedKey = try store.loadAPIKey()
        try require(storedKey == "smoke-key", "密钥没有成功保存回读")
        try await eventually("保存后刷新候选") { let models = await engine.models; return !store.radioLoading && models.contains("new-model") }
        try require(!store.radioActive && av.currentItem === item && !store.wantsPlayback, "保存设置打断了普通播放")
        store.startRadio(); store.pause()
        try await eventually("启用已准备的电台") { store.radioActive && store.current?.sourceId == "a" }
        let models = await engine.models
        try require(models.count == 1, "准备好的候选被重复请求")
    }
    private func testSettingsWhileLoading() async throws {
        let music = try SmokeMusic(), engine = SmokeRecommendations(delay: 300_000_000)
        let (store, _) = try environment(music: music, engine: engine); defer { clean(store) }
        store.toggleFavorite(smokeTrack("seed")); store.startRadio()
        try await eventually("首个推荐请求") { await engine.models.count == 1 }
        try store.saveSettings(RecommendationSettings(model: "changed-model"), apiKey: "")
        store.pause()
        try await eventually("新设置生效") { let models = await engine.models; return !store.radioLoading && store.current != nil && models.last == "changed-model" }
        try await Task.sleep(for: .milliseconds(350))
        try require(!store.wantsPlayback, "新推荐覆盖了用户暂停")
    }
    private func testRestore() async throws {
        let music = try SmokeMusic(), engine = SmokeRecommendations()
        var snapshot = LibrarySnapshot(); snapshot.favorites = [smokeTrack("seed")]
        var persisted = RadioPersistence(); persisted.isActive = true; persisted.savedAtMs = RadioClock.nowMs - 7 * 3_600_000
        persisted.pending = [RadioRecommendation(track: smokeTrack("expired"))]; snapshot.radio = persisted
        let (store, _) = try environment(music: music, engine: engine, snapshot: snapshot); defer { clean(store) }
        store.restoreRadioIfNeeded(); store.restoreRadioIfNeeded()
        try await eventually("过期电台重建") { store.radioActive && store.current != nil }
        let calls = await engine.models.count
        try require(calls == 1, "过期恢复重复请求")
        persisted.savedAtMs = RadioClock.nowMs; snapshot.radio = persisted
        let (cached, cachedAV) = try environment(music: music, snapshot: snapshot); defer { clean(cached) }
        cached.restoreRadioIfNeeded()
        try require(cached.radioActive && cached.current?.sourceId == "expired" && !cached.wantsPlayback && cachedAV.currentItem == nil, "有效缓存没有暂停恢复")
    }
    private func testShuffle() async throws {
        let music = try SmokeMusic(), (store, av) = try environment(music: music); defer { clean(store) }
        for id in ["a", "b", "c", "d"] { store.toggleFavorite(smokeTrack(id)) }
        store.playFavorites(shuffle: true); store.pause()
        try await eventually("随机播放") { av.currentItem?.status == .readyToPlay }
        try require(Set(store.queue.tracks.map(\.id)) == Set(store.favorites.map(\.id)) && store.queue.tracks.count == 4, "随机播放丢失或重复歌曲")
    }
    private func testEndOfQueueDuringEmptyAutoRefill() async throws {
        let music = try SmokeMusic()
        let engine = ControlledSmokeRecommendations()
        let (store, av) = try environment(music: music, engine: engine, refillRetryDelay: .milliseconds(100)); defer { clean(store) }
        store.toggleFavorite(smokeTrack("seed"))
        store.startRadio()
        try await engine.waitForCall(1)
        await engine.finish(1, ids: ["a"])
        try await eventually("首曲就绪") { store.current?.sourceId == "a" && av.currentItem?.status == .readyToPlay }
        // Auto-refill starts while playing the only track.
        try await engine.waitForCall(2)
        // Song finishes while the non-forced refill is still in flight.
        NotificationCenter.default.post(name: .AVPlayerItemDidPlayToEndTime, object: av.currentItem)
        try await Task.sleep(for: .milliseconds(50))
        // Non-forced refill returns empty; store must force-refill instead of killing radio.
        await engine.finish(2, ids: [])
        try await eventually("触发强制补歌") {
            await engine.callCount() >= 3 || !store.radioActive
        }
        try require(store.radioActive, "空自动补歌导致电台被提前停止")
        try await engine.waitForCall(3)
        // First forced refill fails transiently; store retries once before giving up.
        await engine.fail(3, message: "transient")
        try await engine.waitForCall(4)
        await engine.finish(4, ids: ["b", "c"])
        try await eventually("续播新曲") { store.current?.sourceId == "b" && av.currentItem?.status == .readyToPlay }
        try require(store.radioActive && store.wantsPlayback, "强制补歌后未保持电台播放")
    }
    private func testMidSongStallRecovery() async throws {
        let server = try HangingHTTPServer()
        defer { server.close() }
        let music = try SmokeMusic()
        await music.configure(stalledURL: server.urlString)
        let (store, av) = try environment(music: music, stallTimeout: .milliseconds(400), recoveryDelay: .milliseconds(50))
        defer { clean(store) }
        let track = smokeTrack("stalled")
        store.play([track], startingAt: track)
        try await eventually("缓冲超时后自动重解析并起播") {
            let count = await music.resolves["stalled"] ?? 0
            return count >= 2 && av.currentItem?.status == .readyToPlay && av.timeControlStatus == .playing
        }
        // Simulate a mid-song AVPlayer stall notification and verify automatic resume.
        av.pause()
        try await eventually("模拟器暂停生效") { av.timeControlStatus == .paused }
        NotificationCenter.default.post(name: .AVPlayerItemPlaybackStalled, object: av.currentItem)
        try await eventually("卡顿通知后自动续播") { av.timeControlStatus == .playing && store.wantsPlayback }
    }
    private func testForegroundDoesNotWaitForSlowBackup() async throws {
        let music = try SmokeMusic()
        await music.configure(delays: ["a": 20_000_000, "b": 4_000_000_000, "c": 4_000_000_000])
        let engine = SmokeRecommendations(ids: ["a", "b", "c", "d"])
        let (store, av) = try environment(music: music, engine: engine); defer { clean(store) }
        store.toggleFavorite(smokeTrack("seed"))
        let started = ContinuousClock.now
        store.startRadio()
        try await eventually("首曲就绪") { store.current?.sourceId == "a" && av.currentItem?.status == .readyToPlay }
        let elapsed = ContinuousClock.now - started
        try require(elapsed < .seconds(2), "首播被慢速备选轨道拖慢：\(elapsed)")
    }
}
