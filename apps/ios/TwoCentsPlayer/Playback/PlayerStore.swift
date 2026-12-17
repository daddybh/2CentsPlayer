import AVFoundation
import AudioToolbox
import MediaPlayer
import Observation
import PlayerCore
import UIKit
import OSLog

@Observable @MainActor
final class PlayerStore {
    let music: any MusicServing
    private(set) var queue = PlaybackQueue()
    private(set) var favorites: [Track] = []
    private(set) var recent: [Track] = []
    private(set) var isPlaying = false
    private(set) var wantsPlayback = false
    private(set) var isPreparing = false
    private(set) var audioQuality: AudioQualityInfo?
    private(set) var audioQualityLoading = false
    private(set) var position: Double = 0
    private(set) var duration: Double = 0
    private(set) var lyricLines: [LyricLine] = []
    private(set) var lyricCredits: [LyricCredit] = []
    private(set) var lyricsLoading = false
    private(set) var lyricsFailed = false
    private(set) var rawLyrics = ""
    private(set) var lyricsStatus = ""
    let radio: RadioController
    var radioActive: Bool { radio.active }
    var radioLoading: Bool { radio.loading }
    var radioMessage: String { radio.message }
    var radioSteerLabel: String? { radio.steerLabel }
    var reasons: [String: String] { radio.reasons }
    var errorMessage: String?
    var settings: RecommendationSettings
    var current: Track? { queue.current }
    var canGoNext: Bool { current != nil }
    var canGoPrevious: Bool { current != nil }

    @ObservationIgnored private let preparation: PlaybackPreparation
    @ObservationIgnored private let lyricsLibrary: LyricsLibrary
    @ObservationIgnored private let player: AVPlayer
    @ObservationIgnored private let storage: LibraryStore
    @ObservationIgnored private let keychain: KeychainStore
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let systemIntegration: Bool
    @ObservationIgnored private let stallTimeout: Duration
    @ObservationIgnored private let recoveryDelay: Duration
    @ObservationIgnored private let refillRetryDelay: Duration
    @ObservationIgnored private var storageWritable = true
    @ObservationIgnored private var playTask: Task<Void, Never>?
    @ObservationIgnored private var lyricsTask: Task<Void, Never>?
    @ObservationIgnored private var artworkTask: Task<Void, Never>?
    @ObservationIgnored private var radioTask: Task<Void, Never>?
    @ObservationIgnored private var prefetchTask: Task<Void, Never>?
    @ObservationIgnored private var metadataTask: Task<Void, Never>?
    @ObservationIgnored private var audioQualityTask: Task<Void, Never>?
    @ObservationIgnored private var stallTask: Task<Void, Never>?
    @ObservationIgnored private var recoveryTask: Task<Void, Never>?
    @ObservationIgnored private var refillRetryTask: Task<Void, Never>?
    @ObservationIgnored private var lyricsGeneration = UUID()
    @ObservationIgnored private var requestedLyricsId: String?
    @ObservationIgnored private var catalogDurationMs = 0
    @ObservationIgnored private var playRadioAfterPreparation = false
    @ObservationIgnored private var isResolving = false
    @ObservationIgnored private var generation = UUID()
    @ObservationIgnored private var radioGeneration = UUID()
    @ObservationIgnored private var radioTaskId = UUID()
    @ObservationIgnored private var itemObservation: NSKeyValueObservation?
    @ObservationIgnored private var rateObservation: NSKeyValueObservation?
    @ObservationIgnored private var timeObserver: Any?
    @ObservationIgnored private var notifications: [NSObjectProtocol] = []
    @ObservationIgnored private var commands: [(MPRemoteCommand, Any)] = []
    @ObservationIgnored private var artwork: MPMediaItemArtwork?
    @ObservationIgnored private var resumeAfterInterruption = false
    @ObservationIgnored private var checkpointTicks = 0
    @ObservationIgnored private var playbackRecoveryAttempt = 0
    @ObservationIgnored private var unavailableProbeCount = 0
    @ObservationIgnored private var advanceAfterRefill = false
    @ObservationIgnored private var pendingForcedRefill = false
    @ObservationIgnored private var drainedRefillRetried = false
    @ObservationIgnored private var backgroundTaskId: UIBackgroundTaskIdentifier = .invalid

    init(music: any MusicServing = MusicService(), storage: LibraryStore = LibraryStore(),
         keychain: KeychainStore = KeychainStore(), defaults: UserDefaults = .standard, player: AVPlayer = AVPlayer(),
         systemIntegration: Bool = true, recommender: (any RadioRecommending)? = nil,
         stallTimeout: Duration = .seconds(12), recoveryDelay: Duration = .milliseconds(800),
         refillRetryDelay: Duration = .seconds(2)) {
        preparation = PlaybackPreparation(music: music)
        lyricsLibrary = LyricsLibrary(music: music)
        self.music = music; self.storage = storage; self.keychain = keychain; self.defaults = defaults; self.player = player
        self.systemIntegration = systemIntegration
        self.stallTimeout = stallTimeout; self.recoveryDelay = recoveryDelay; self.refillRetryDelay = refillRetryDelay
        let logger = Logger(subsystem: "com.twocents.player", category: "radio")
        radio = RadioController(engine: recommender ?? RadioService(music: music, diagnostic: { logger.debug("\($0, privacy: .public)") }))
        settings = defaults.data(forKey: "recommendation-settings").flatMap { try? JSONDecoder().decode(RecommendationSettings.self, from: $0) } ?? RecommendationSettings()
        do {
            let snapshot = try storage.load()
            favorites = snapshot.favorites; recent = snapshot.recent
            queue = snapshot.queue
            catalogDurationMs = queue.current?.durationMs ?? 0
            duration = Double(catalogDurationMs) / 1000
            position = snapshot.position.isFinite ? min(max(0, snapshot.position), duration) : 0
            var persistence = snapshot.radio ?? RadioPersistence()
            if snapshot.radio == nil {
                // Migrate the initial iOS build's permanent blocks to Android's time-bounded feedback.
                for id in snapshot.blockedTrackIDs {
                    let parts = id.split(separator: ":", maxSplits: 1).map(String.init)
                    let track = (favorites + recent + queue.tracks).first { $0.id == id }
                        ?? Track(source: TrackSource(rawValue: parts.first ?? "") ?? .netease,
                                 sourceId: parts.last ?? id, title: "", artist: "")
                    persistence.history.record(RadioFeedbackEvent(track: track, type: .strongNegative, now: RadioClock.nowMs), inRadio: true, now: RadioClock.nowMs)
                }
            }
            radio.restore(persistence)
            if let first = radio.session?.queuedRecommendations.first {
                queue.replace(radio.session!.queuedRecommendations.map(\.track), startingAt: first.track.id)
                position = 0; catalogDurationMs = first.track.durationMs; duration = Double(catalogDurationMs) / 1000
            }
        } catch {
            storageWritable = false // Preserve a damaged/newer library instead of silently overwriting it.
            errorMessage = "音乐库读取失败，原文件已保留：\(error.localizedDescription)"
        }
        if systemIntegration { installSystemIntegration() }
        rateObservation = player.observe(\.timeControlStatus, options: [.new]) { [weak self] _, _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                let status = self.player.timeControlStatus
                self.isPlaying = status == .playing
                self.isPreparing = self.isResolving || (self.wantsPlayback && status == .waitingToPlayAtSpecifiedRate)
                if status == .playing {
                    self.cancelStallWatchdog()
                    if !self.advanceAfterRefill { self.endBackgroundTask() }
                } else {
                    self.armStallWatchdogIfNeeded()
                }
                self.updateNowPlaying()
            }
        }
        timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 1, preferredTimescale: 600), queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self, self.player.currentItem != nil else { return }
                let time = self.player.currentTime()
                if time.seconds.isFinite { self.position = max(0, time.seconds) }
                if let track = self.current { self.radio.observeProgress(track, positionMs: Int64(self.position * 1000), isPlaying: self.player.rate > 0) }
                if self.rejectShortAudioIfNeeded() { return }
                if let duration = self.player.currentItem?.duration.seconds, duration.isFinite, duration > 0 { self.duration = duration }
                if self.isPlaying && self.position > 0, let track = self.current { self.radio.expose(track) }
                if self.isPlaying && self.position >= 3 { self.unavailableProbeCount = 0; self.playbackRecoveryAttempt = 0 }
                self.updateNowPlaying()
                self.checkpointTicks += 1
                if self.checkpointTicks % 5 == 0 { self.persist() }
                if self.isPlaying && self.queue.remaining <= 3 { self.refillRadio() }
            }
        }
        let center = NotificationCenter.default
        notifications.append(center.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: nil, queue: .main) { [weak self] notification in
            guard let item = notification.object as? AVPlayerItem else { return }
            Task { @MainActor [weak self] in
                guard let self, item === self.player.currentItem else { return }
                if self.rejectShortAudioIfNeeded() { return }
                if item.duration.seconds.isFinite { self.position = item.duration.seconds }
                self.recordCompletion()
                if self.canGoNext { self.advance(manual: false) }
                else {
                    self.pause()
                    if self.radioActive { self.advanceAfterRefill = true; self.refillRadio(force: true) }
                }
            }
        })
        notifications.append(center.addObserver(forName: .AVPlayerItemFailedToPlayToEndTime, object: nil, queue: .main) { [weak self] notification in
            guard let item = notification.object as? AVPlayerItem else { return }
            Task { @MainActor [weak self] in
                guard let self, item === self.player.currentItem else { return }
                self.recoverPlayback("播放中断，请重试或切换下一首")
            }
        })
        notifications.append(center.addObserver(forName: .AVPlayerItemPlaybackStalled, object: nil, queue: .main) { [weak self] notification in
            guard let item = notification.object as? AVPlayerItem else { return }
            Task { @MainActor [weak self] in
                guard let self, item === self.player.currentItem, self.wantsPlayback else { return }
                try? self.activateAudio()
                self.player.play()
                self.armStallWatchdogIfNeeded()
            }
        })
    }

    deinit {
        playTask?.cancel(); lyricsTask?.cancel(); artworkTask?.cancel(); radioTask?.cancel(); prefetchTask?.cancel(); metadataTask?.cancel(); audioQualityTask?.cancel()
        stallTask?.cancel(); recoveryTask?.cancel(); refillRetryTask?.cancel()
        if backgroundTaskId != .invalid {
            let id = backgroundTaskId
            Task { @MainActor in UIApplication.shared.endBackgroundTask(id) }
        }
        if let timeObserver { player.removeTimeObserver(timeObserver) }
        notifications.forEach(NotificationCenter.default.removeObserver)
        commands.forEach { $0.0.removeTarget($0.1) }
    }

    func play(_ tracks: [Track], startingAt track: Track) {
        recordCompletion()
        stopRadio(collapseQueue: false)
        radio.explicitReplay(track)
        queue.replace(tracks, startingAt: track.id)
        beginCurrent()
    }

    func playFavorites(shuffle: Bool) {
        let tracks = shuffle ? favorites.shuffled() : favorites
        if let first = tracks.first { play(tracks, startingAt: first) }
    }

    func restoreRadioIfNeeded() {
        guard radio.needsStartupRefresh else { return }
        radio.consumeStartupRefresh()
        if favorites.isEmpty { stopRadio(message: "先收藏几首喜欢的歌，再开启电台"); return }
        startRadio()
    }

    func selectQueueIndex(_ index: Int) {
        guard queue.tracks.indices.contains(index) else { return }
        if index != queue.index, let track = current { radio.skip(track, positionMs: Int(position * 1000), durationMs: Int(duration * 1000)) }
        guard queue.select(index) else { return }
        if let track = current { radio.explicitReplay(track) }
        beginCurrent()
    }

    func next() { advance(manual: true) }

    private func advance(manual: Bool) {
        if manual, let track = current { radio.skip(track, positionMs: Int(position * 1000), durationMs: Int(duration * 1000)) }
        let nextIndex: Int
        if radioActive {
            let excluded = (radio.session?.unavailableTrackIds ?? [])
                .union(radio.session?.skippedTrackIds ?? [])
                .union(radio.session?.discardedTrackIds ?? [])
            nextIndex = queue.tracks.indices.dropFirst(queue.index + 1).first { !excluded.contains(queue.tracks[$0].id) } ?? queue.tracks.count
        } else { nextIndex = queue.tracks.isEmpty ? 0 : (queue.index + 1) % queue.tracks.count }
        guard queue.select(nextIndex) else {
            pause()
            if radioActive { advanceAfterRefill = true; refillRadio(force: true) }
            return
        }
        if manual && radio.shouldReplanAfterSkip {
            // 连续早跳：当前方向不对。只保留马上要播的一首，其余推荐作废并立刻换方向。
            let retained = Array(queue.tracks.prefix(nextIndex + 1))
            replanRadioQueue(retained: retained, statusLabel: "收到，换个方向…", startingAt: queue.tracks[nextIndex].id)
            beginCurrent()
            return
        }
        beginCurrent()
        refillRadio()
    }

    private func recordCompletion() {
        if let track = current { radio.complete(track, positionMs: Int(position * 1000), durationMs: Int(duration * 1000)) }
    }

    func previous() {
        guard !queue.tracks.isEmpty else { return }
        recordCompletion()
        let previous = radioActive ? max(0, queue.index - 1) : (queue.index + queue.tracks.count - 1) % queue.tracks.count
        guard queue.select(previous) else { return }
        if let track = current { radio.explicitReplay(track) }
        beginCurrent()
    }

    func togglePlayback() { wantsPlayback || isPlaying ? pause() : resume() }

    func pause() {
        wantsPlayback = false
        playRadioAfterPreparation = false
        radio.consumeStartupRefresh()
        advanceAfterRefill = false
        pendingForcedRefill = false
        drainedRefillRetried = false
        refillRetryTask?.cancel(); refillRetryTask = nil
        recoveryTask?.cancel(); recoveryTask = nil
        cancelStallWatchdog()
        endBackgroundTask()
        resumeAfterInterruption = false
        player.pause()
        isPlaying = false
        updateNowPlaying(); persist()
    }

    func resume() {
        radio.consumeStartupRefresh()
        guard current != nil else { return }
        wantsPlayback = true
        if player.currentItem == nil { beginCurrent(startPosition: position); return }
        do { try activateAudio(); player.play(); armStallWatchdogIfNeeded() }
        catch { failPlayback(error.localizedDescription) }
        updateNowPlaying()
    }

    func seek(_ seconds: Double) {
        guard seconds.isFinite else { return }
        if let track = current { radio.replay(track, targetMs: Int(max(0, seconds) * 1000), previousMs: Int(position * 1000)) }
        position = min(max(0, seconds), duration)
        player.seek(to: CMTime(seconds: position, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
        updateNowPlaying(); persist()
    }

    func retryPlayback() {
        playbackRecoveryAttempt = 0
        beginCurrent(startPosition: position, recovering: true)
    }

    private func beginCurrent(startPosition: Double = 0, recovering: Bool = false, autoplay: Bool = true) {
        guard let track = current else { return }
        if !recovering { playbackRecoveryAttempt = 0 }
        radio.beginTrack(track)
        advanceAfterRefill = false
        pendingForcedRefill = false
        drainedRefillRetried = false
        generation = UUID()
        let token = generation
        playTask?.cancel(); lyricsTask?.cancel(); artworkTask?.cancel(); prefetchTask?.cancel(); metadataTask?.cancel(); audioQualityTask?.cancel()
        recoveryTask?.cancel(); recoveryTask = nil
        refillRetryTask?.cancel(); refillRetryTask = nil
        cancelStallWatchdog()
        if autoplay { beginBackgroundTaskIfNeeded() } else { endBackgroundTask() }
        itemObservation = nil
        audioQuality = nil; audioQualityLoading = true
        player.pause()
        player.currentItem?.cancelPendingSeeks()
        player.currentItem?.asset.cancelLoading()
        player.replaceCurrentItem(with: nil)
        isPlaying = false; isPreparing = true; isResolving = true; wantsPlayback = autoplay
        position = startPosition; catalogDurationMs = track.durationMs; duration = Double(track.durationMs) / 1000
        errorMessage = nil; artwork = nil
        requestedLyricsId = nil; loadLyrics()
        enrichCurrentTrack(token: token)
        updateNowPlaying(); persist()
        let isRadioSelection = radioActive
        let blocked = (radio.session?.unavailableTrackIds ?? [])
            .union(radio.session?.skippedTrackIds ?? [])
            .union(radio.session?.discardedTrackIds ?? [])
        let window = isRadioSelection ? Array(queue.tracks.dropFirst(queue.index).filter { $0.id == track.id || !blocked.contains($0.id) }.prefix(3)) : [track]
        playTask = Task { [weak self] in
            guard let self else { return }
            do {
                await self.preparation.retainRequests(for: Set(self.queue.tracks.map(\.id)))
                let results = try await self.preparation.firstPlayable(window, forceFirst: recovering)
                try Task.checkCancellation()
                guard self.generation == token else { return }
                if isRadioSelection {
                    for result in results where result.prepared == nil { self.radio.markUnavailable(result.original) }
                }
                guard let prepared = results.compactMap(\.prepared).first else {
                    throw PlayerError.message(results.first?.errorMessage ?? "暂时没有可播放的音源")
                }
                guard let liveIndex = self.queue.tracks.firstIndex(where: { $0.id == prepared.track.id }),
                      let url = URL(string: prepared.track.audioUrl) else {
                    throw PlayerError.message("播放地址异常，正在尝试恢复")
                }
                let changedSelection = prepared.track.id != track.id
                let existing = self.queue.tracks[liveIndex]
                var resolved = existing.mergingMetadata(from: prepared.track)
                resolved.audioUrl = prepared.track.audioUrl
                self.queue.select(liveIndex); self.queue.update(resolved)
                self.catalogDurationMs = max(existing.durationMs, prepared.catalogDurationMs)
                self.duration = Double(resolved.durationMs) / 1000
                if changedSelection {
                    self.position = 0; self.radio.beginTrack(resolved)
                    self.metadataTask?.cancel(); self.artworkTask?.cancel(); self.artwork = nil
                    self.requestedLyricsId = nil; self.loadLyrics(); self.enrichCurrentTrack(token: token)
                }
                self.radio.markAvailable(resolved)
                let item: AVPlayerItem
                if let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" {
                    let asset = AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": ["User-Agent": "okhttp/3.10.0"]])
                    item = AVPlayerItem(asset: asset)
                } else {
                    item = AVPlayerItem(url: url)
                }
                self.isResolving = false
                self.player.replaceCurrentItem(with: item)
                self.itemObservation = item.observe(\.status, options: [.initial, .new]) { [weak self] item, _ in
                    Task { @MainActor [weak self] in
                        guard let self, self.generation == token, item === self.player.currentItem else { return }
                        if item.status == .failed { self.recoverPlayback("音源加载失败，请重试或切换下一首") }
                        else if item.status == .readyToPlay {
                            self.isPreparing = false
                            if self.rejectShortAudioIfNeeded() { return }
                            self.readAudioQuality(item, token: token)
                        }
                    }
                }
                let desiredPosition = changedSelection ? 0 : self.position
                if desiredPosition > 0 {
                    self.player.seek(to: CMTime(seconds: desiredPosition, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero, completionHandler: { _ in })
                }
                if self.wantsPlayback {
                    try self.activateAudio()
                    self.player.play()
                    self.armStallWatchdogIfNeeded()
                }
                self.recent.removeAll { $0.id == resolved.id }
                self.recent.insert(resolved.withoutStream, at: 0)
                self.recent = Array(self.recent.prefix(100))
                self.persist(); self.updateNowPlaying(); self.loadArtwork(resolved, token: token)
                self.prefetchQueue()
            } catch {
                guard !Task.isCancelled, self.generation == token else { return }
                self.recoverPlayback(error.localizedDescription)
            }
        }
    }

    private func readAudioQuality(_ item: AVPlayerItem, token: UUID) {
        audioQualityTask?.cancel()
        audioQualityLoading = true
        audioQualityTask = Task { [weak self] in
            guard let self else { return }
            defer { if self.generation == token { self.audioQualityLoading = false } }
            do {
                let tracks = try await item.asset.loadTracks(withMediaType: .audio)
                guard let track = tracks.first else { return }
                let descriptions = try await track.load(.formatDescriptions)
                guard let description = descriptions.first,
                      let basic = CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointee else { return }
                let codec: String
                switch basic.mFormatID {
                case kAudioFormatFLAC: codec = "FLAC"
                case kAudioFormatAppleLossless: codec = "ALAC"
                case kAudioFormatMPEGLayer3: codec = "MP3"
                case kAudioFormatMPEG4AAC, kAudioFormatMPEG4AAC_HE, kAudioFormatMPEG4AAC_HE_V2: codec = "AAC"
                case kAudioFormatLinearPCM: codec = "PCM"
                case kAudioFormatOpus: codec = "Opus"
                default: return
                }
                let rate = (try? await track.load(.estimatedDataRate)) ?? 0
                try Task.checkCancellation()
                guard self.generation == token, self.player.currentItem === item else { return }
                self.audioQuality = AudioQualityInfo(
                    codec: codec,
                    bitRate: rate.isFinite && rate > 0 && rate < Float(Int32.max) ? Int(rate) : 0,
                    sampleRate: basic.mSampleRate.isFinite && basic.mSampleRate > 0 && basic.mSampleRate < Double(Int32.max) ? Int(basic.mSampleRate) : 0,
                    bitDepth: Int(basic.mBitsPerChannel), estimatedBitRate: true)
            } catch { /* Audio metadata must never delay or interrupt playback. */ }
        }
    }

    func loadLyrics(force: Bool = false) {
        guard let track = current, force || requestedLyricsId != track.id else { return }
        lyricsTask?.cancel(); lyricsGeneration = UUID()
        let token = lyricsGeneration
        requestedLyricsId = track.id; lyricsLoading = true; lyricsFailed = false
        lyricLines = []; lyricCredits = []; rawLyrics = ""; lyricsStatus = "正在载入歌词…"
        updateNowPlaying()
        lyricsTask = Task { [weak self] in
            guard let self else { return }
            do {
                let content = try await self.lyricsLibrary.load(track, force: force)
                guard !Task.isCancelled, self.lyricsGeneration == token, self.current?.id == track.id else { return }
                self.lyricLines = content.lines; self.lyricCredits = content.credits; self.rawLyrics = content.plainText
                self.lyricsStatus = content.lines.isEmpty && content.plainText.isEmpty ? "这首歌暂时没有歌词" : ""
                self.lyricsLoading = false
                self.updateNowPlaying()
            } catch {
                guard !Task.isCancelled, self.lyricsGeneration == token, self.current?.id == track.id else { return }
                self.lyricsLoading = false; self.lyricsFailed = true
                self.lyricsStatus = "歌词加载失败，请重试"
            }
        }
    }

    private func enrichCurrentTrack(token: UUID) {
        guard let track = current, track.needsMetadata else { return }
        metadataTask = Task { [weak self] in
            guard let self else { return }
            do {
                let enriched = try await self.music.metadata(track)
                guard !Task.isCancelled, self.generation == token, let current = self.current, current.id == track.id else { return }
                let merged = current.mergingMetadata(from: enriched)
                self.queue.update(merged)
                if self.catalogDurationMs <= 0 { self.catalogDurationMs = enriched.durationMs }
                let actualDuration = self.player.currentItem?.duration.seconds ?? .nan
                if !actualDuration.isFinite || actualDuration <= 0 { self.duration = Double(merged.durationMs) / 1000 }
                self.favorites = self.favorites.map { $0.id == track.id ? $0.mergingMetadata(from: enriched).withoutStream : $0 }
                self.recent = self.recent.map { $0.id == track.id ? $0.mergingMetadata(from: enriched).withoutStream : $0 }
                self.radio.enrich(merged)
                self.loadArtwork(merged, token: token); self.updateNowPlaying(); self.persist()
                _ = self.rejectShortAudioIfNeeded()
            } catch { /* Metadata is optional; a failed lookup must not interrupt audio. */ }
        }
    }

    private func prefetchQueue() {
        prefetchTask?.cancel()
        let token = generation
        let tracks = Array(queue.tracks.dropFirst(queue.index + 1).prefix(12))
        guard !tracks.isEmpty else { return }
        prefetchTask = Task { [weak self] in
            guard let self else { return }
            // Prepare the immediate next song first, then bounded windows of three.
            var batches: [[Track]] = [[tracks[0]]]
            for start in stride(from: 1, to: tracks.count, by: 3) { batches.append(Array(tracks.dropFirst(start).prefix(3))) }
            for batch in batches {
                do {
                    let results = try await self.preparation.window(batch)
                    guard !Task.isCancelled, self.generation == token else { return }
                    var unavailable = Set<String>()
                    for result in results {
                        if let prepared = result.prepared, let existing = self.queue.tracks.first(where: { $0.id == prepared.track.id }) {
                            var merged = existing.mergingMetadata(from: prepared.track); merged.audioUrl = prepared.track.audioUrl
                            self.queue.update(merged)
                        } else if self.radioActive && self.current?.id != result.original.id {
                            self.radio.markUnavailable(result.original); unavailable.insert(result.original.id)
                        }
                    }
                    self.queue.removeUpcoming(ids: unavailable)
                    self.persist()
                } catch { return }
            }
            guard !Task.isCancelled, self.generation == token else { return }
            self.refillRadio()
        }
    }

    @discardableResult private func rejectShortAudioIfNeeded() -> Bool {
        guard radioActive, let track = current, let item = player.currentItem, item.status == .readyToPlay,
              item.duration.seconds.isFinite, item.duration.seconds > 0 else { return false }
        let actual = Int(item.duration.seconds * 1000)
        guard !PlaybackQuality.accepts(catalogMs: catalogDurationMs, resolvedMs: actual, isPreview: false) else { return false }
        let shouldPlay = wantsPlayback
        radio.markUnavailable(track)
        errorMessage = "已跳过异常短音源：\(track.title)"
        player.pause()
        player.currentItem?.cancelPendingSeeks()
        player.currentItem?.asset.cancelLoading()
        player.replaceCurrentItem(with: nil)
        isPlaying = false; isPreparing = false; isResolving = false
        unavailableProbeCount += 1
        Task { await preparation.invalidate(track.id) }
        if unavailableProbeCount < 3 && shouldPlay { advance(manual: false) }
        else if shouldPlay { stopRadio(message: "音源暂时不可用，请稍后重试"); pause() }
        else { wantsPlayback = false; persist(); updateNowPlaying() }
        return true
    }

    private func recoverPlayback(_ message: String) {
        guard recoveryTask == nil else { return }
        let shouldPlay = wantsPlayback
        if playbackRecoveryAttempt < 1 {
            playbackRecoveryAttempt += 1
            cancelStallWatchdog()
            let token = generation
            let delay = recoveryDelay
            if shouldPlay { isPreparing = true }
            recoveryTask = Task { [weak self] in
                try? await Task.sleep(for: delay)
                guard !Task.isCancelled, let self, self.generation == token else { return }
                self.recoveryTask = nil
                self.beginCurrent(startPosition: self.position, recovering: true, autoplay: shouldPlay && self.wantsPlayback)
            }
            return
        }
        if let track = current { radio.markUnavailable(track) }
        failPlayback(message)
        if shouldPlay {
            unavailableProbeCount += 1
            if unavailableProbeCount < 3 && queue.remaining > 0 { advance(manual: false) }
            else if radioActive && unavailableProbeCount < 3 && queue.remaining == 0 { advanceAfterRefill = true; refillRadio(force: true) }
            else if radioActive { stopRadio(message: "暂时没有可播放的推荐歌曲，可稍后重试") }
        }
    }

    private func failPlayback(_ message: String) {
        audioQualityTask?.cancel(); audioQualityLoading = false
        recoveryTask?.cancel(); recoveryTask = nil
        cancelStallWatchdog()
        endBackgroundTask()
        player.pause()
        player.currentItem?.cancelPendingSeeks()
        player.currentItem?.asset.cancelLoading()
        player.replaceCurrentItem(with: nil)
        wantsPlayback = false; isPlaying = false; isPreparing = false; isResolving = false
        errorMessage = message
        updateNowPlaying(); persist()
    }

    private func cancelStallWatchdog() {
        stallTask?.cancel()
        stallTask = nil
    }

    private func armStallWatchdogIfNeeded() {
        guard wantsPlayback, !isResolving, player.currentItem != nil, player.timeControlStatus != .playing else {
            cancelStallWatchdog()
            return
        }
        guard stallTask == nil, recoveryTask == nil else { return }
        let token = generation
        let timeout = stallTimeout
        let grace = min(timeout, .seconds(2))
        stallTask = Task { [weak self] in
            try? await Task.sleep(for: timeout)
            guard !Task.isCancelled, let self, self.generation == token else { return }
            guard self.wantsPlayback, !self.isResolving, self.player.currentItem != nil, self.player.timeControlStatus != .playing else {
                self.stallTask = nil
                return
            }
            if self.player.timeControlStatus == .paused {
                try? self.activateAudio()
                self.player.play()
                try? await Task.sleep(for: grace)
                guard !Task.isCancelled, self.generation == token else { return }
            }
            self.stallTask = nil
            guard self.wantsPlayback, !self.isResolving, self.player.currentItem != nil, self.player.timeControlStatus != .playing else { return }
            self.recoverPlayback("音频缓冲超时，正在尝试恢复播放")
        }
    }

    private func beginBackgroundTaskIfNeeded() {
        guard systemIntegration, backgroundTaskId == .invalid else { return }
        backgroundTaskId = UIApplication.shared.beginBackgroundTask(withName: "TwoCentsRadioTransition") { [weak self] in
            Task { @MainActor [weak self] in self?.endBackgroundTask() }
        }
    }

    private func endBackgroundTask() {
        guard backgroundTaskId != .invalid else { return }
        let id = backgroundTaskId
        backgroundTaskId = .invalid
        UIApplication.shared.endBackgroundTask(id)
    }

    func isFavorite(_ track: Track) -> Bool { favorites.contains { $0.id == track.id } }
    func toggleFavorite(_ track: Track) {
        if isFavorite(track) { favorites.removeAll { $0.id == track.id } }
        else { favorites.insert(track.withoutStream, at: 0); radio.favorite(track) }
        persist()
    }

    func dislikeCurrent() {
        guard let track = current else { return }
        radio.dislike(track)
        persist()
        advance(manual: false)
    }

    func undoRadioDislike() { _ = radio.undoDislike(); persist() }

    /// 设置收听诉求：预设标签（放松、粤语…）、自定义一句话，或 nil 回到「懂我」。
    /// 电台进行中时保留当前歌曲，立即按新诉求重排后续队列；未开启时直接开播。
    func setRadioSteer(label: String?, customText: String? = nil) {
        guard radio.updateSteer(label: label, customText: customText) else { return }
        persist()
        guard !favorites.isEmpty else { return }
        let status = radio.steerLabel.map { "按「\($0)」重新挑选…" } ?? "回到懂你模式…"
        if radioActive {
            let retained = queue.tracks.isEmpty ? [] : Array(queue.tracks.prefix(min(queue.tracks.count, queue.index + 1)))
            replanRadioQueue(retained: retained, statusLabel: status, startingAt: current?.id)
        } else if !radioLoading {
            startRadio(autoplay: true)
        }
    }

    private func replanRadioQueue(retained: [Track], statusLabel: String, startingAt startId: String?) {
        let retainedIds = Set(retained.map(\.id))
        prefetchTask?.cancel()
        radioGeneration = UUID()
        radioTask?.cancel()
        radioTask = nil
        refillRetryTask?.cancel(); refillRetryTask = nil
        pendingForcedRefill = false; drainedRefillRetried = false
        radio.replan(retainedIds: retainedIds, statusLabel: statusLabel)
        if !retained.isEmpty, let targetId = startId ?? retained.first?.id {
            queue.replace(retained, startingAt: targetId)
        }
        persist()
        refillRadio(force: true)
    }

    func loadAPIKey() throws -> String { try keychain.load() }
    private func recommendationKey() -> String {
        do { return try keychain.load() }
        catch {
            errorMessage = "推荐密钥暂不可读，本次使用相似歌曲推荐。\(error.localizedDescription)"
            return ""
        }
    }
    func saveSettings(_ settings: RecommendationSettings, apiKey: String) throws {
        if !apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            _ = try settings.completionsURL()
            guard !settings.model.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { throw PlayerError.message("请输入模型名称") }
        }
        try keychain.save(apiKey.trimmingCharacters(in: .whitespacesAndNewlines))
        defaults.set(try JSONEncoder().encode(settings), forKey: "recommendation-settings")
        self.settings = settings
        let shouldStart = radioActive || (radioLoading && playRadioAfterPreparation)
        radioGeneration = UUID(); radioTask?.cancel(); radioTask = nil
        refillRetryTask?.cancel(); refillRetryTask = nil
        pendingForcedRefill = false; drainedRefillRetried = false
        radio.cancelPendingWork()
        if !favorites.isEmpty { startRadio(autoplay: shouldStart) }
    }

    func startRadio(autoplay: Bool = true) {
        guard !radioLoading, radioTask == nil else { return }
        if radioActive { refillRadio(force: true); return }
        playRadioAfterPreparation = autoplay
        if autoplay, let prepared = radio.activatePrepared(), let first = prepared.first {
            queue.replace(prepared.map(\.track), startingAt: first.track.id)
            beginCurrent(); return
        }
        radioGeneration = UUID()
        let token = radioGeneration
        let taskId = UUID()
        radioTaskId = taskId
        radioTask = Task { [weak self] in
            guard let self else { return }
            defer { if self.radioTaskId == taskId { self.radioTask = nil } }
            do {
                let tracks = try await self.radio.start(favorites: self.favorites, settings: self.settings, apiKey: self.recommendationKey(), activate: autoplay)
                guard !Task.isCancelled, self.radioGeneration == token else { return }
                if autoplay, let first = tracks.first {
                    self.queue.replace(tracks.map(\.track), startingAt: first.track.id)
                    self.unavailableProbeCount = 0
                    self.beginCurrent(autoplay: self.playRadioAfterPreparation)
                }
                self.persist()
            } catch {
                if !Task.isCancelled, self.radioGeneration == token { self.errorMessage = error.localizedDescription }
            }
        }
    }

    func stopRadio(message: String? = nil, collapseQueue: Bool = true) {
        let wasActive = radioActive, wasResolving = isResolving, shouldPlay = wantsPlayback
        radioGeneration = UUID(); radioTask?.cancel(); radioTask = nil
        refillRetryTask?.cancel(); refillRetryTask = nil
        recoveryTask?.cancel(); recoveryTask = nil
        radio.stop(message: message)
        playRadioAfterPreparation = false; advanceAfterRefill = false
        pendingForcedRefill = false; drainedRefillRetried = false
        endBackgroundTask()
        if collapseQueue && wasActive, let track = current {
            prefetchTask?.cancel()
            queue.replace([track], startingAt: track.id)
            if wasResolving { beginCurrent(startPosition: position, autoplay: shouldPlay) }
            else {
                let token = generation
                Task { [weak self] in
                    guard let self, self.generation == token else { return }
                    await self.preparation.retainRequests(for: Set(self.queue.tracks.map(\.id)))
                }
            }
        }
        updateNowPlaying(); persist()
    }

    private func refillRadio(force: Bool = false) {
        guard radioActive else { return }
        if !force && !radio.canAutoRefill(currentId: current?.id) { return }
        if advanceAfterRefill { beginBackgroundTaskIfNeeded() }
        if radioTask != nil {
            if force { pendingForcedRefill = true }
            return
        }
        guard force || queue.remaining <= 3 else { return }
        refillRetryTask?.cancel(); refillRetryTask = nil
        let token = radioGeneration
        let taskId = UUID()
        radioTaskId = taskId
        radioTask = Task { [weak self] in
            guard let self else { return }
            defer { if self.radioTaskId == taskId { self.radioTask = nil } }
            do {
                let tracks = try await self.radio.refill(favorites: self.favorites, settings: self.settings,
                    apiKey: self.recommendationKey(), currentId: self.current?.id, force: force, waitingForTrack: self.advanceAfterRefill)
                guard !Task.isCancelled, self.radioGeneration == token else { return }
                if !tracks.isEmpty {
                    self.pendingForcedRefill = false
                    self.drainedRefillRetried = false
                    let oldId = self.current?.id
                    let queuedIds = Set(self.radio.session?.queuedRecommendations.map(\.track.id) ?? [])
                    let unavailable = self.radio.session?.unavailableTrackIds ?? []
                    let skipped = self.radio.session?.skippedTrackIds ?? []
                    let discarded = self.radio.session?.discardedTrackIds ?? []
                    let retained = self.queue.tracks.dropFirst(self.queue.index).filter {
                        $0.id == oldId || (queuedIds.contains($0.id) && !unavailable.contains($0.id) && !skipped.contains($0.id) && !discarded.contains($0.id))
                    }
                    self.queue.replace(Array(retained) + tracks.map(\.track), startingAt: oldId ?? tracks[0].track.id)
                    var didAdvance = false
                    if self.advanceAfterRefill {
                        self.advanceAfterRefill = false
                        if let index = self.queue.tracks.firstIndex(where: { $0.id == tracks[0].track.id }) {
                            self.queue.select(index); self.beginCurrent()
                            didAdvance = true
                        }
                    }
                    if !didAdvance { self.prefetchQueue() }
                } else if self.advanceAfterRefill && (self.pendingForcedRefill || !force) {
                    self.pendingForcedRefill = false
                    self.radioTask = nil
                    self.refillRadio(force: true)
                    return
                } else if self.advanceAfterRefill {
                    self.handleDrainedRefillFailure(token: token)
                } else {
                    self.pendingForcedRefill = false
                }
                self.persist()
            } catch {
                guard !Task.isCancelled, self.radioGeneration == token else { return }
                self.errorMessage = error.localizedDescription
                if self.advanceAfterRefill {
                    self.handleDrainedRefillFailure(token: token)
                } else {
                    self.pendingForcedRefill = false
                }
            }
        }
    }

    private func handleDrainedRefillFailure(token: UUID) {
        if !drainedRefillRetried {
            drainedRefillRetried = true
            pendingForcedRefill = false
            radioTask = nil
            let delay = refillRetryDelay
            refillRetryTask?.cancel()
            refillRetryTask = Task { [weak self] in
                try? await Task.sleep(for: delay)
                guard !Task.isCancelled, let self, self.radioGeneration == token, self.radioActive, self.advanceAfterRefill else { return }
                self.refillRetryTask = nil
                self.refillRadio(force: true)
            }
        } else {
            pendingForcedRefill = false
            pause(); stopRadio(message: "暂时没有更多歌曲")
        }
    }

    func persist() {
        guard storageWritable else { return }
        var snapshot = LibrarySnapshot()
        snapshot.favorites = favorites; snapshot.recent = recent; snapshot.radio = radio.persistence()
        snapshot.queue = queue; snapshot.position = position
        do { try storage.save(snapshot) }
        catch { errorMessage = "音乐库保存失败：\(error.localizedDescription)" }
    }

    private func activateAudio() throws {
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playback, mode: .default, policy: .longFormAudio)
        try session.setActive(true)
    }

    private func installSystemIntegration() {
        let remote = MPRemoteCommandCenter.shared()
        func register(_ command: MPRemoteCommand, action: @escaping @MainActor (PlayerStore) -> Void) {
            let target = command.addTarget { [weak self] _ in
                Task { @MainActor [weak self] in if let self { action(self) } }
                return .success
            }
            commands.append((command, target))
        }
        register(remote.playCommand) { $0.resume() }
        register(remote.pauseCommand) { $0.pause() }
        register(remote.togglePlayPauseCommand) { $0.togglePlayback() }
        register(remote.nextTrackCommand) { $0.next() }
        register(remote.previousTrackCommand) { $0.previous() }
        let seekTarget = remote.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let event = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            let position = event.positionTime
            Task { @MainActor [weak self] in self?.seek(position) }
            return .success
        }
        commands.append((remote.changePlaybackPositionCommand, seekTarget))
        let center = NotificationCenter.default
        notifications.append(center.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] notification in
            let type = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            let options = notification.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            Task { @MainActor [weak self] in
                guard let self else { return }
                if type == AVAudioSession.InterruptionType.began.rawValue {
                    let shouldResume = self.wantsPlayback
                    self.pause(); self.resumeAfterInterruption = shouldResume
                } else if type == AVAudioSession.InterruptionType.ended.rawValue {
                    let shouldResume = self.resumeAfterInterruption && AVAudioSession.InterruptionOptions(rawValue: options).contains(.shouldResume)
                    self.resumeAfterInterruption = false
                    if shouldResume { self.resume() }
                }
            }
        })
        notifications.append(center.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] notification in
            let reason = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
            if reason == AVAudioSession.RouteChangeReason.oldDeviceUnavailable.rawValue {
                Task { @MainActor [weak self] in self?.pause() }
            }
        })
        notifications.append(center.addObserver(forName: AVAudioSession.mediaServicesWereResetNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.failPlayback("系统音频服务已重启，点击播放继续收听")
            }
        })
    }

    private func loadArtwork(_ track: Track, token: UUID) {
        guard let url = URL(string: track.coverUrl), url.scheme == "https" else { return }
        artworkTask = Task { [weak self] in
            guard let (data, _) = try? await URLSession.shared.data(from: url), !Task.isCancelled,
                  let image = UIImage(data: data), let self, self.generation == token else { return }
            self.artwork = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
            self.updateNowPlaying()
        }
    }

    private func updateNowPlaying() {
        guard let track = current else { MPNowPlayingInfoCenter.default().nowPlayingInfo = nil; return }
        // The system media card has no separate timed-lyrics field. Use its
        // subtitle for the active line while retaining the song title and artwork.
        let lyric = Lyrics.currentLine(in: lyricLines, at: position).map { lyricLines[$0].text }
        var info: [String: Any] = [MPMediaItemPropertyTitle: track.title, MPMediaItemPropertyArtist: lyric ?? track.artist,
            MPMediaItemPropertyAlbumTitle: track.album, MPMediaItemPropertyPlaybackDuration: duration,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: position, MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? 1.0 : 0.0,
            MPNowPlayingInfoPropertyMediaType: MPNowPlayingInfoMediaType.audio.rawValue]
        if let artwork { info[MPMediaItemPropertyArtwork] = artwork }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
        MPRemoteCommandCenter.shared().nextTrackCommand.isEnabled = canGoNext
        MPRemoteCommandCenter.shared().previousTrackCommand.isEnabled = canGoPrevious
    }
}
