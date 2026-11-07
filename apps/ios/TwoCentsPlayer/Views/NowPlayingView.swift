import AVKit
import SwiftUI
import PlayerCore

struct MiniPlayer: View {
    @Environment(PlayerStore.self) private var player
    let open: () -> Void
    var body: some View {
        if let track = player.current {
            VStack(spacing: 0) {
                HStack(spacing: 4) {
                    Button(action: open) {
                        HStack(spacing: 12) {
                            Artwork(url: track.coverUrl, size: 44)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(track.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                                Text(player.isPreparing ? "正在准备播放…" : track.artist).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                            }
                            Spacer(minLength: 0)
                        }.contentShape(Rectangle())
                    }.buttonStyle(.plain).accessibilityLabel("展开正在播放").accessibilityIdentifier("miniPlayer")
                    IconButton(title: player.wantsPlayback ? "暂停" : "播放", symbol: player.wantsPlayback ? "pause.fill" : "play.fill", color: RoomTheme.mint) { player.togglePlayback() }
                    IconButton(title: "下一首", symbol: "forward.end.fill") { player.next() }.disabled(!player.canGoNext)
                }.padding(.horizontal, 16).padding(.vertical, 10)
                ProgressView(value: min(player.position, max(1, player.duration)), total: max(1, player.duration))
                    .tint(RoomTheme.mint).accessibilityHidden(true)
            }.background(RoomTheme.surface)
        }
    }
}

struct NowPlayingView: View {
    @Environment(PlayerStore.self) private var player
    @Environment(\.dismiss) private var dismiss
    @State private var scrubPosition: Double?
    @State private var isScrubbing = false
    @State private var showQueue = false
    @State private var showLyrics = false
    var body: some View {
        NavigationStack {
            GeometryReader { geometry in
                if let track = player.current {
                    VStack(spacing: 8) {
                        Spacer(minLength: 0)
                        Artwork(url: track.coverUrl, size: max(0, min(300, geometry.size.width - 48, geometry.size.height - 380)))
                            .shadow(color: RoomTheme.lavender.opacity(0.12), radius: 20, y: 8)
                        Spacer(minLength: 0)
                        HStack(alignment: .top, spacing: 12) {
                            VStack(alignment: .leading, spacing: 8) {
                                Text(track.title).font(.title2.weight(.semibold)).lineLimit(1)
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack {
                                        ForEach(track.artist.components(separatedBy: CharacterSet(charactersIn: ",、/" )).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }, id: \.self) { name in
                                            NavigationLink { ArtistLookupView(name: name) } label: { Text(name).lineLimit(1).foregroundStyle(RoomTheme.mint) }
                                        }
                                    }
                                }
                                if !track.album.isEmpty { Text(track.album).font(.caption).foregroundStyle(.secondary).lineLimit(1) }
                            }
                            Spacer(minLength: 0)
                            IconButton(title: player.isFavorite(track) ? "取消收藏" : "收藏", symbol: player.isFavorite(track) ? "heart.fill" : "heart", color: RoomTheme.coral) { player.toggleFavorite(track) }
                        }
                        Label(player.audioQuality?.summary ?? (player.audioQualityLoading ? "正在识别音质…" : "音质信息暂不可用"), systemImage: "waveform")
                            .font(.caption).foregroundStyle(RoomTheme.mint)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .accessibilityLabel("实际音质：\(player.audioQuality?.summary ?? "暂未识别")")
                            .accessibilityIdentifier("audioQuality")
                        VStack(spacing: 4) {
                            Slider(value: Binding(get: { isScrubbing ? (scrubPosition ?? player.position) : player.position }, set: { scrubPosition = $0 }),
                                   in: 0...max(1, player.duration)) { editing in
                                isScrubbing = editing
                                if !editing, let value = scrubPosition { player.seek(value); scrubPosition = nil }
                            }.disabled(player.duration <= 0).accessibilityLabel("播放进度")
                                .accessibilityValue("\(clockText(player.position))，共 \(clockText(player.duration))")
                            HStack {
                                Text(clockText(isScrubbing ? scrubPosition ?? player.position : player.position))
                                Spacer()
                                Text(clockText(player.duration))
                            }.font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                        }
                        HStack(spacing: 32) {
                            IconButton(title: "上一首", symbol: "backward.end.fill") { player.previous() }.disabled(!player.canGoPrevious)
                            Button { player.togglePlayback() } label: {
                                ZStack {
                                    Circle().fill(RoomTheme.mint)
                                    if player.isPreparing { ProgressView().tint(RoomTheme.background) }
                                    else { Image(systemName: player.wantsPlayback ? "pause.fill" : "play.fill").font(.title).foregroundStyle(RoomTheme.background) }
                                }.frame(width: 64, height: 64)
                            }.buttonStyle(.plain).accessibilityLabel(player.wantsPlayback ? "暂停" : "播放").accessibilityIdentifier("mainPlayPause")
                            IconButton(title: "下一首", symbol: "forward.end.fill") { player.next() }.disabled(!player.canGoNext)
                        }
                        if let message = player.errorMessage {
                            Text(message).lineLimit(1).font(.caption).foregroundStyle(RoomTheme.coral)
                            Button("重试播放") { player.retryPlayback() }.frame(minHeight: 44)
                        }
                        HStack {
                            Button("歌词", systemImage: "quote.bubble") { showLyrics = true }.frame(minHeight: 48)
                            Spacer()
                            AirPlayButton().frame(width: 48, height: 48).accessibilityLabel("选择 AirPlay 输出设备")
                            Spacer()
                            Button("队列", systemImage: "list.bullet") { showQueue = true }.frame(minHeight: 48)
                        }.font(.subheadline).foregroundStyle(RoomTheme.lavender)
                        Text(track.source.label).font(.caption2).foregroundStyle(.secondary)
                    }.padding(.horizontal, 24).padding(.vertical, 8).frame(maxWidth: 560).frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }.roomPage().navigationTitle("正在播放").navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .topBarLeading) { Button("收起", systemImage: "chevron.down") { dismiss() } }
                    ToolbarItem(placement: .topBarTrailing) {
                        if player.radioActive {
                            Menu("更多", systemImage: "ellipsis") {
                                Button("不喜欢这首", systemImage: "hand.thumbsdown") { player.dislikeCurrent() }
                                if player.radio.feedbackNotice != nil { Button("撤销不喜欢") { player.undoRadioDislike() } }
                            }
                        }
                    }
                }
                .sheet(isPresented: $showQueue) { QueueView() }
                .navigationDestination(isPresented: $showLyrics) { LyricsView() }
                .onChange(of: player.current?.id) { _, _ in isScrubbing = false; scrubPosition = nil }
        }.presentationDragIndicator(.visible)
    }
}

struct QueueView: View {
    @Environment(PlayerStore.self) private var player
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(spacing: 0) {
                    ForEach(Array(player.queue.tracks.enumerated()), id: \.element.id) { index, track in
                        TrackRow(track: track) { player.selectQueueIndex(index) }
                    }
                }.padding(20).frame(maxWidth: 720).frame(maxWidth: .infinity)
            }.roomPage().navigationTitle("播放队列 · \(player.queue.tracks.count)").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } } }
        }.presentationDragIndicator(.visible)
    }
}

struct LyricsView: View {
    @Environment(PlayerStore.self) private var player
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var followsPlayback = true
    private var activeLine: Int? { Lyrics.currentLine(in: player.lyricLines, at: player.position) }
    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 24) {
                    if let track = player.current {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(track.title).font(.title2.bold()).accessibilityAddTraits(.isHeader)
                            Text(track.artist).font(.subheadline).foregroundStyle(.secondary)
                        }
                    }
                    if !player.lyricCredits.isEmpty {
                        VStack(alignment: .leading, spacing: 8) {
                            ForEach(player.lyricCredits) { credit in
                                HStack(alignment: .top, spacing: 12) {
                                    Text(credit.role).foregroundStyle(RoomTheme.lavender)
                                    Text(credit.name).foregroundStyle(.secondary)
                                }.font(.caption)
                            }
                        }.accessibilityElement(children: .combine)
                    }
                    if player.lyricsLoading {
                        ProgressView("正在载入歌词…").frame(maxWidth: .infinity)
                    } else if !player.lyricsStatus.isEmpty {
                        Text(player.lyricsStatus).foregroundStyle(.secondary)
                        Button(player.lyricsFailed ? "重试歌词" : "刷新歌词", systemImage: "arrow.clockwise") { player.loadLyrics(force: true) }
                            .frame(minHeight: 48)
                    } else if player.lyricLines.isEmpty {
                        Text(player.rawLyrics).font(.title3).lineSpacing(12)
                    }
                    ForEach(player.lyricLines) { line in
                        Button {
                            followsPlayback = true
                            player.seek(line.time)
                        } label: {
                            Text(line.text).font(.title3.weight(.medium))
                                .foregroundStyle(activeLine == line.id ? RoomTheme.mint : .secondary)
                                .frame(maxWidth: .infinity, minHeight: 48, alignment: .leading)
                        }.buttonStyle(.plain).id(line.id)
                            .accessibilityLabel("\(line.text)，跳到 \(clockText(line.time))")
                    }
                }.padding(28).frame(maxWidth: 720).frame(maxWidth: .infinity)
            }
            .simultaneousGesture(DragGesture(minimumDistance: 12).onChanged { _ in followsPlayback = false })
            .roomPage()
            .safeAreaInset(edge: .bottom, spacing: 0) {
                VStack(spacing: 4) {
                    if !followsPlayback && activeLine != nil {
                        Button("回到当前行", systemImage: "arrow.uturn.backward") {
                            followsPlayback = true
                            scrollToCurrent(proxy)
                        }.font(.subheadline).frame(minHeight: 44).accessibilityIdentifier("followLyrics")
                    }
                    LyricsPlaybackControls()
                }.frame(maxWidth: 720).frame(maxWidth: .infinity).background(RoomTheme.surface)
            }
            .onChange(of: activeLine) { _, _ in if followsPlayback { scrollToCurrent(proxy) } }
            .onChange(of: player.lyricLines.count) { _, _ in if followsPlayback { scrollToCurrent(proxy) } }
            .onChange(of: player.current?.id) { _, _ in followsPlayback = true }
        }
        .navigationTitle("歌词").navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .topBarTrailing) {
            Button("刷新歌词", systemImage: "arrow.clockwise") { player.loadLyrics(force: true) }
                .disabled(player.lyricsLoading).accessibilityIdentifier("reloadLyrics")
        } }
        .task(id: player.current?.id) { player.loadLyrics() }
    }
    private func scrollToCurrent(_ proxy: ScrollViewProxy) {
        guard let activeLine else { return }
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.25)) { proxy.scrollTo(activeLine, anchor: .center) }
    }
}

private struct LyricsPlaybackControls: View {
    @Environment(PlayerStore.self) private var player
    @State private var scrub: Double?
    @State private var dragging = false
    var body: some View {
        VStack(spacing: 4) {
            Slider(value: Binding(get: { dragging ? (scrub ?? player.position) : min(player.position, max(1, player.duration)) }, set: { scrub = $0 }),
                   in: 0...max(1, player.duration)) { editing in
                dragging = editing
                if !editing, let scrub { player.seek(scrub); self.scrub = nil }
            }.disabled(player.duration <= 0).accessibilityLabel("歌词页播放进度")
                .accessibilityValue("\(clockText(player.position))，共 \(clockText(player.duration))")
            HStack {
                Text(clockText(dragging ? scrub ?? player.position : player.position))
                Spacer()
                Text(clockText(player.duration))
            }.font(.caption.monospacedDigit()).foregroundStyle(.secondary)
            HStack(spacing: 16) {
                if let track = player.current {
                    IconButton(title: player.isFavorite(track) ? "取消收藏" : "收藏", symbol: player.isFavorite(track) ? "heart.fill" : "heart", color: RoomTheme.coral) { player.toggleFavorite(track) }
                }
                Spacer(minLength: 0)
                IconButton(title: "上一首", symbol: "backward.end.fill") { player.previous() }.disabled(!player.canGoPrevious)
                IconButton(title: player.wantsPlayback ? "暂停" : "播放", symbol: player.wantsPlayback ? "pause.fill" : "play.fill", color: RoomTheme.mint) { player.togglePlayback() }
                    .accessibilityIdentifier("lyricsPlayPause")
                IconButton(title: "下一首", symbol: "forward.end.fill") { player.next() }.disabled(!player.canGoNext)
                Spacer(minLength: 0)
            }
        }.padding(.horizontal, 24).padding(.vertical, 10)
            .onChange(of: player.current?.id) { _, _ in dragging = false; scrub = nil }
    }
}

private struct AirPlayButton: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let view = AVRoutePickerView()
        view.tintColor = UIColor(RoomTheme.lavender)
        view.activeTintColor = UIColor(RoomTheme.mint)
        return view
    }
    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}
}
