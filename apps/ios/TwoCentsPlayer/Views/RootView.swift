import SwiftUI
import PlayerCore

private enum Destination: String, Identifiable {
    case player, settings
    var id: String { rawValue }
}

struct RootView: View {
    @Environment(PlayerStore.self) private var player
    @State private var tab = 0
    @State private var destination: Destination?

    var body: some View {
        TabView(selection: $tab) {
            page { HomeView(openSearch: { tab = 2 }, openCharts: { tab = 1 }, openPlayer: { destination = .player }) }
                .tabItem { Label("首页", systemImage: "house") }.tag(0)
            page { ChartsView() }.tabItem { Label("发现", systemImage: "square.grid.2x2") }.tag(1)
            page { SearchView() }.tabItem { Label("搜索", systemImage: "magnifyingglass") }.tag(2)
            page { LibraryView() }.tabItem { Label("音乐库", systemImage: "music.note.list") }.tag(3)
        }
        .sheet(item: $destination) { destination in
            switch destination {
            case .player: NowPlayingView()
            case .settings: SettingsView()
            }
        }
    }

    private func page<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        NavigationStack {
            content()
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("设置", systemImage: "slider.horizontal.3") { destination = .settings }
                    }
                }
                .toolbarBackground(RoomTheme.background, for: .navigationBar, .tabBar)
                .navigationBarTitleDisplayMode(.large)
        }
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    VStack(spacing: 0) {
                        if let notice = player.radio.feedbackNotice {
                            HStack {
                                Text("已减少对「\(notice.title)」的推荐").font(.caption)
                                Spacer()
                                Button("撤销") { player.undoRadioDislike() }.frame(minHeight: 44)
                            }.padding(.horizontal, 16).background(RoomTheme.surface)
                        }
                        if let message = player.errorMessage {
                            HStack(alignment: .top) {
                                Text(message).font(.caption).foregroundStyle(RoomTheme.coral).accessibilityIdentifier("playbackError")
                                Spacer(minLength: 4)
                                Button("关闭") { player.errorMessage = nil }.font(.caption).frame(minHeight: 44)
                            }.padding(.horizontal, 16).background(RoomTheme.surface)
                        }
                        if player.current != nil { MiniPlayer(open: { destination = .player }) }
                    }
                }
    }
}

struct HomeView: View {
    @Environment(PlayerStore.self) private var player
    let openSearch: () -> Void
    let openCharts: () -> Void
    let openPlayer: () -> Void

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                VStack(alignment: .leading, spacing: 8) {
                    Text("YOUR LISTENING ROOM").font(.caption.weight(.semibold)).tracking(3).foregroundStyle(RoomTheme.lavender)
                    Text("给生活，一点旋律。").font(.system(.largeTitle, design: .serif).weight(.medium))
                    Text("慢下来，听一首喜欢的歌。").foregroundStyle(.secondary)
                }.padding(.top, 8)
                Button(action: openSearch) {
                    Label("搜索歌曲、歌手或专辑", systemImage: "magnifyingglass")
                        .frame(maxWidth: .infinity, alignment: .leading).padding(18)
                        .background(RoomTheme.surface, in: RoundedRectangle(cornerRadius: 18))
                }.buttonStyle(.plain).foregroundStyle(.secondary)
                radioCard
                if !player.favorites.isEmpty {
                    RadioSteerBar(
                        selectedLabel: player.radioSteerLabel,
                        onSelect: { label in player.setRadioSteer(label: label) },
                        onCustom: { text in player.setRadioSteer(label: nil, customText: text) }
                    )
                }
                HStack {
                    Label("此刻流行", systemImage: "chart.line.uptrend.xyaxis").font(.title3.bold())
                    Spacer()
                    Button("浏览榜单", action: openCharts).frame(minHeight: 44)
                }
                Button(action: openCharts) {
                    HStack(spacing: 16) {
                        Image(systemName: "waveform.path").font(.largeTitle).foregroundStyle(RoomTheme.lavender)
                        VStack(alignment: .leading, spacing: 6) {
                            Text("发现新的共鸣").font(.headline)
                            Text("从热歌到小众，逛逛今天的音乐榜单").font(.subheadline).foregroundStyle(.secondary)
                        }
                        Spacer(minLength: 0)
                        Image(systemName: "arrow.up.right")
                    }.roomCard()
                }.buttonStyle(.plain)
                if let current = player.current {
                    Text("继续收听").font(.title3.bold()).accessibilityAddTraits(.isHeader)
                    TrackRow(track: current, action: openPlayer)
                }
                if !player.recent.isEmpty {
                    Text("最近的旋律").font(.title3.bold()).accessibilityAddTraits(.isHeader)
                    TrackList(tracks: Array(player.recent.prefix(5)))
                }
                Text("2CENTS PLAYER · 好音乐，值得多听一点")
                    .font(.caption2).tracking(1).foregroundStyle(.secondary).padding(.vertical, 10)
            }.padding(20).frame(maxWidth: 720)
                .frame(maxWidth: .infinity)
        }.roomPage().navigationTitle("听音室")
    }

    private var radioCard: some View {
        VStack(alignment: .leading, spacing: 20) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 8) {
                    Label("为你调频", systemImage: "sparkles").font(.caption.weight(.medium)).foregroundStyle(RoomTheme.lavender)
                    Text("探索电台").font(.system(.title, design: .serif).weight(.semibold))
                }
                Spacer()
                ZStack {
                    ForEach(0..<4) { index in Circle().stroke(RoomTheme.lavender.opacity(0.15 + Double(index) * 0.1), lineWidth: 1).padding(CGFloat(index * 8)) }
                    Circle().fill(RoomTheme.mint).frame(width: 18, height: 18)
                }.frame(width: 88, height: 88).accessibilityHidden(true)
            }
            Text(player.favorites.isEmpty ? "收藏几首喜欢的歌，让下一首更懂你。" : player.radioMessage)
                .font(.subheadline).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            if player.radioLoading {
                HStack { ProgressView(); Text("正在为你选歌…").font(.subheadline); Spacer(); Button("取消") { player.stopRadio() } }
            } else {
                Button {
                    if player.favorites.isEmpty { openSearch() } else { player.startRadio() }
                } label: {
                    Label(player.favorites.isEmpty ? "去找喜欢的歌" : (player.radioActive ? "补充推荐" : "开启探索"), systemImage: player.favorites.isEmpty ? "magnifyingglass" : "play.fill")
                        .font(.headline).frame(maxWidth: .infinity).padding(.vertical, 14)
                }.buttonStyle(.plain).foregroundStyle(RoomTheme.background)
                    .background(RoomTheme.mint, in: Capsule())
            }
            if player.radioActive { Button("关闭电台，继续当前歌曲") { player.stopRadio() }.font(.caption).frame(minHeight: 44) }
        }.roomCard()
    }
}

struct RadioSteerBar: View {
    let selectedLabel: String?
    let onSelect: (String?) -> Void
    let onCustom: (String) -> Void

    @State private var isEditing = false
    @State private var customInput = ""

    private var presetLabels: [String] { RadioSteer.presets.map(\.label) }
    private var activeCustomLabel: String? {
        guard let selectedLabel, !presetLabels.contains(selectedLabel) else { return nil }
        return selectedLabel
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("此刻想听")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.secondary)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    chip(label: "懂我", isSelected: selectedLabel == nil) {
                        onSelect(nil)
                    }
                    ForEach(presetLabels, id: \.self) { label in
                        chip(label: label, isSelected: selectedLabel == label) {
                            onSelect(label)
                        }
                    }
                    chip(label: activeCustomLabel.map { "“\($0)”" } ?? "说一句…", isSelected: activeCustomLabel != nil) {
                        customInput = activeCustomLabel ?? ""
                        isEditing = true
                    }
                }
            }
        }
        .alert("想听点什么？", isPresented: $isEditing) {
            TextField("比如：下雨天适合的爵士，或者 周杰伦早期那种", text: $customInput)
            Button("取消", role: .cancel) {}
            Button("就听这个") {
                let trimmed = customInput.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmed.isEmpty { onCustom(String(trimmed.prefix(RadioSteer.maxCustomLength))) }
            }
        }
    }

    private func chip(label: String, isSelected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .font(.subheadline.weight(.medium))
                .lineLimit(1)
                .padding(.horizontal, 16)
                .padding(.vertical, 9)
                .foregroundStyle(isSelected ? RoomTheme.background : .primary)
                .background(isSelected ? RoomTheme.mint : RoomTheme.surface, in: Capsule())
                .overlay(Capsule().strokeBorder(isSelected ? RoomTheme.mint : .white.opacity(0.10)))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isSelected ? .isSelected : [])
    }
}

struct LibraryView: View {
    @Environment(PlayerStore.self) private var player
    @State private var showRecent = false
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Picker("音乐库分类", selection: $showRecent) {
                    Text("喜欢的音乐").tag(false)
                    Text("最近播放").tag(true)
                }.pickerStyle(.segmented)
                let tracks = showRecent ? player.recent : player.favorites
                if tracks.isEmpty {
                    StatusCard(title: showRecent ? "还没有播放记录" : "把喜欢的歌留在这里", message: "在搜索或榜单中找到歌曲，点亮爱心，就能随时再听。", symbol: "heart")
                } else {
                    HStack {
                        Text("\(tracks.count) 首歌曲").foregroundStyle(.secondary)
                        Spacer()
                    }
                    HStack(spacing: 16) {
                        Button("播放全部", systemImage: "play.fill") {
                            if showRecent { if let first = tracks.first { player.play(tracks, startingAt: first) } }
                            else { player.playFavorites(shuffle: false) }
                        }.frame(maxWidth: .infinity, minHeight: 48).buttonStyle(.borderedProminent).foregroundStyle(RoomTheme.background)
                        if !showRecent {
                            Button("随机播放", systemImage: "shuffle") { player.playFavorites(shuffle: true) }
                                .frame(maxWidth: .infinity, minHeight: 48).buttonStyle(.bordered)
                        }
                    }
                    Text("点歌将替换当前播放队列").font(.caption).foregroundStyle(.secondary)
                    TrackList(tracks: tracks)
                }
            }.padding(20).frame(maxWidth: 720).frame(maxWidth: .infinity)
        }.roomPage().navigationTitle("音乐库")
    }
}
