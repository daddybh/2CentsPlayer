import SwiftUI
import PlayerCore

struct ChartsView: View {
    @Environment(PlayerStore.self) private var player
    @State private var charts: [MusicChart] = []
    @State private var category = ChartCategory.all
    @State private var isLoading = false
    @State private var error: String?
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Text("听见此刻，也发现不同。").foregroundStyle(.secondary)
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
            }.padding(20).frame(maxWidth: 720).frame(maxWidth: .infinity)
        }.roomPage().navigationTitle("发现")
            .task { if charts.isEmpty { await load() } }
            .refreshable { await load() }
            .navigationDestination(for: MusicChart.self) { ChartDetailView(chart: $0) }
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
