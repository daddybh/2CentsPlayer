import SwiftUI
import PlayerCore

struct ChartsView: View {
    @Environment(PlayerStore.self) private var player
    @State private var showArtists = false
    @State private var artists: [MusicArtist] = []
    @State private var isLoadingArtists = false
    @State private var artistsError: String?
    @State private var charts: [MusicChart] = []
    @State private var category = ChartCategory.all
    @State private var isLoading = false
    @State private var error: String?
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Text("听见此刻，也发现不同。").foregroundStyle(.secondary)
                Picker("发现内容", selection: $showArtists) {
                    Text("榜单").tag(false)
                    Text("歌手").tag(true)
                }.pickerStyle(.segmented)
                if showArtists {
                    PopularArtistsView(artists: artists, isLoading: isLoadingArtists, error: artistsError, load: loadArtists)
                } else {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack {
                            ForEach(ChartCategory.allCases, id: \.self) { item in
                                Button(item.rawValue) { category = item }
                                    .font(.subheadline.weight(.medium)).padding(.horizontal, 18).frame(minHeight: 44)
                                    .foregroundStyle(category == item ? RoomTheme.background : .white)
                                    .background(category == item ? RoomTheme.mint : RoomTheme.surface, in: Capsule())
                                    .accessibilityAddTraits(category == item ? .isSelected : [])
                            }
                        }
                    }
                    if isLoading && charts.isEmpty { ProgressView("正在载入榜单…").frame(maxWidth: .infinity).padding(40) }
                    if let error {
                        Text(error).foregroundStyle(RoomTheme.coral)
                        Button("重试") { Task { await load() } }.frame(minHeight: 44)
                    }
                    LazyVStack(spacing: 14) {
                        ForEach(charts.filter { category == .all || $0.category == category }) { chart in
                            NavigationLink(value: chart) {
                                HStack(spacing: 16) {
                                    Artwork(url: chart.coverUrl, size: 84)
                                    VStack(alignment: .leading, spacing: 8) {
                                        Text(chart.name).font(.headline).foregroundStyle(.white)
                                        Text("\(chart.updateFrequency) · \(chart.trackCount) 首").font(.caption).foregroundStyle(.secondary)
                                        Text(chart.category.rawValue).font(.caption).foregroundStyle(RoomTheme.lavender)
                                    }
                                    Spacer(minLength: 0)
                                    Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary)
                                }.roomCard()
                            }.buttonStyle(.plain)
                        }
                    }
                    if !isLoading && error == nil && charts.isEmpty { StatusCard(title: "暂时没有榜单", message: "下拉刷新后再试试。") }
                }
            }.padding(20).frame(maxWidth: 720).frame(maxWidth: .infinity)
        }.roomPage().navigationTitle("发现")
            .task { if showArtists { await loadArtists() } else { await load() } }
            .refreshable { if showArtists { await loadArtists() } else { await load() } }
            .onChange(of: showArtists) { _, value in if !value { Task { await load() } } }
            .navigationDestination(for: MusicChart.self) { ChartDetailView(chart: $0) }
    }
    private func loadArtists() async {
        guard !isLoadingArtists else { return }
        isLoadingArtists = true; artistsError = nil
        defer { isLoadingArtists = false }
        do { let value = try await player.music.popularArtists(); try Task.checkCancellation(); artists = value }
        catch { if !Task.isCancelled { artistsError = error.localizedDescription } }
    }

    private func load() async {
        guard !isLoading else { return }
        isLoading = true; error = nil
        defer { isLoading = false }
        do { let value = try await player.music.charts(); try Task.checkCancellation(); charts = value }
        catch { if !Task.isCancelled { self.error = error.localizedDescription } }
    }
}

struct ChartDetailView: View {
    @Environment(PlayerStore.self) private var player
    let chart: MusicChart
    @State private var tracks: [Track] = []
    @State private var isLoading = false
    @State private var error: String?
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                HStack(spacing: 20) {
                    Artwork(url: chart.coverUrl, size: 100)
                    VStack(alignment: .leading, spacing: 10) {
                        Text(chart.name).font(.title2.bold())
                        Text(chart.updateFrequency).font(.subheadline).foregroundStyle(RoomTheme.lavender)
                    }
                }
                if !chart.description.isEmpty { Text(chart.description).font(.subheadline).foregroundStyle(.secondary).lineLimit(5) }
                if !tracks.isEmpty {
                    Button("播放全部", systemImage: "play.fill") { if let first = tracks.first { player.play(tracks, startingAt: first) } }
                        .buttonStyle(.borderedProminent).foregroundStyle(RoomTheme.background).controlSize(.large)
                    Text("已载入 \(tracks.count) 首 · 播放将替换当前队列").font(.caption).foregroundStyle(.secondary)
                    TrackList(tracks: tracks)
                }
                if isLoading { ProgressView("正在载入歌曲…").frame(maxWidth: .infinity) }
                if let error { Text(error).foregroundStyle(RoomTheme.coral); Button("重试") { Task { await load() } }.frame(minHeight: 44) }
                if !isLoading && tracks.isEmpty && error == nil { StatusCard(title: "暂无歌曲", message: "此榜单暂时没有可展示的歌曲。") }
            }.padding(20).frame(maxWidth: 720).frame(maxWidth: .infinity)
        }.roomPage().navigationTitle("榜单详情").navigationBarTitleDisplayMode(.inline)
            .task { await load() }.refreshable { await load() }
    }
    private func load() async {
        guard !isLoading else { return }
        isLoading = true; error = nil
        defer { isLoading = false }
        do { let value = try await player.music.chartTracks(id: chart.id); try Task.checkCancellation(); tracks = value }
        catch { if !Task.isCancelled { self.error = error.localizedDescription } }
    }
}

struct PopularArtistsView: View {
    let artists: [MusicArtist]
    let isLoading: Bool
    let error: String?
    let load: () async -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                VStack(alignment: .leading, spacing: 6) {
                    Text("热门歌手").font(.title2.bold())
                    Text("按受欢迎程度排序 · 网易云热门前 100 位").font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Button { Task { await load() } } label: { Image(systemName: "arrow.clockwise").frame(width: 44, height: 44) }
                    .disabled(isLoading).accessibilityLabel("刷新歌手列表")
            }
            if isLoading { ProgressView("正在载入歌手…").frame(maxWidth: .infinity) }
            if let error {
                Text(error).foregroundStyle(RoomTheme.coral)
                Button("重试") { Task { await load() } }.frame(minHeight: 44)
            }
            LazyVStack(spacing: 12) {
                ForEach(artists) { artist in
                    NavigationLink {
                        ArtistDetailView(artist: artist)
                    } label: {
                        HStack(spacing: 14) {
                            Text(String(format: "%02d", artist.rank)).font(.headline.monospacedDigit())
                                .foregroundStyle(artist.rank <= 3 ? RoomTheme.mint : .secondary).frame(minWidth: 28)
                            Artwork(url: artist.coverUrl, size: 60).clipShape(Circle())
                            Text(artist.name).font(.headline).foregroundStyle(.white)
                            Spacer(minLength: 0)
                            Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary)
                        }.roomCard()
                    }.buttonStyle(.plain)
                }
            }
            if !isLoading && error == nil && artists.isEmpty {
                StatusCard(title: "暂无歌手", message: "点击刷新后再试试。")
            }
        }.task { await load() }
    }

}

struct ArtistDetailView: View {
    @Environment(PlayerStore.self) private var player
    let artist: MusicArtist
    @State private var tracks: [Track] = []
    @State private var isLoading = false
    @State private var error: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                HStack(spacing: 20) {
                    Artwork(url: artist.coverUrl, size: 100).clipShape(Circle())
                    VStack(alignment: .leading, spacing: 8) {
                        Text(artist.name).font(.title2.bold())
                        Text(artist.rank > 0 ? "热门歌手第 \(artist.rank) 位 · 网易云" : "歌手 · 网易云").font(.caption).foregroundStyle(RoomTheme.lavender)
                    }
                }
                Text("热门歌曲").font(.headline)
                if !tracks.isEmpty {
                    Button("播放全部", systemImage: "play.fill") { if let first = tracks.first { player.play(tracks, startingAt: first) } }
                        .buttonStyle(.borderedProminent).foregroundStyle(RoomTheme.background).controlSize(.large)
                    TrackList(tracks: tracks)
                }
                if isLoading { ProgressView("正在载入歌曲…").frame(maxWidth: .infinity) }
                if let error { Text(error).foregroundStyle(RoomTheme.coral); Button("重试") { Task { await load() } }.frame(minHeight: 44) }
                if !isLoading && tracks.isEmpty && error == nil { StatusCard(title: "暂无歌曲", message: "这位歌手暂时没有可展示的热门歌曲。") }
            }.padding(20).frame(maxWidth: 720).frame(maxWidth: .infinity)
        }.roomPage().navigationTitle(artist.name).navigationBarTitleDisplayMode(.inline)
            .task { await load() }.refreshable { await load() }
    }

    private func load() async {
        guard !isLoading else { return }
        isLoading = true; error = nil
        defer { isLoading = false }
        do { let value = try await player.music.artistTracks(id: artist.id); try Task.checkCancellation(); tracks = value }
        catch { if !Task.isCancelled { self.error = error.localizedDescription } }
    }
}

struct ArtistLookupView: View {
    @Environment(PlayerStore.self) private var player
    let name: String
    @State private var artist: MusicArtist?
    @State private var error: String?
    @State private var retry = 0
    var body: some View {
        Group {
            if let artist { ArtistDetailView(artist: artist) }
            else if let error {
                VStack { Text(error); Button("重试") { retry += 1 } }
            } else { ProgressView("正在查找歌手…") }
        }.task(id: retry) {
            error = nil
            do {
                let matches = try await player.music.searchArtists(name)
                try Task.checkCancellation()
                artist = matches.first { $0.name.lowercased() == name.lowercased() }
                if artist == nil { error = "未找到这位歌手" }
            } catch { if !Task.isCancelled { self.error = error.localizedDescription } }
        }.navigationTitle(name)
    }
}
