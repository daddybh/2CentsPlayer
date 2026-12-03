import SwiftUI
import Observation
import PlayerCore

@Observable @MainActor
final class SearchModel {
    private(set) var artist: MusicArtist?
    private(set) var tracks: [Track] = []
    private(set) var isLoading = false
    private(set) var hasSearched = false
    private(set) var message = ""
    private(set) var query = ""
    private var offsets: [TrackSource: Int] = [:]
    private var sources = Set(TrackSource.allCases)
    private var generation = UUID()
    var hasMore: Bool { !sources.isEmpty && hasSearched }

    func search(_ query: String, music: any MusicServing, onSearch: ((String) -> Void)? = nil) async {
        generation = UUID()
        let token = generation
        self.query = query.trimmingCharacters(in: .whitespacesAndNewlines)
        artist = nil; tracks = []; offsets = [:]; sources = Set(TrackSource.allCases); message = ""; hasSearched = false; isLoading = false
        guard !self.query.isEmpty else { return }
        isLoading = true
        do { try await Task.sleep(for: .milliseconds(350)) }
        catch { if generation == token { isLoading = false }; return }
        guard !Task.isCancelled, generation == token else { return }
        onSearch?(self.query)
        let found = try? await music.searchArtists(self.query)
        guard !Task.isCancelled, generation == token else { return }
        artist = found?.first { $0.name.trimmingCharacters(in: .whitespacesAndNewlines) == self.query }
        await fetch(music: music, token: token)
    }

    func loadMore(music: any MusicServing) async {
        guard !isLoading, hasMore else { return }
        await fetch(music: music, token: generation)
    }

    private func fetch(music: any MusicServing, token: UUID) async {
        isLoading = true
        defer { if generation == token { isLoading = false } }
        do {
            let page = try await music.search(query, offsets: offsets, sources: sources)
            guard !Task.isCancelled, generation == token else { return }
            tracks = MusicService.merge(tracks + page.tracks)
            offsets = page.nextOffsets; sources = page.hasMore; message = page.warnings.joined(separator: "，")
            hasSearched = true
        } catch {
            guard !Task.isCancelled, generation == token else { return }
            message = error.localizedDescription; hasSearched = true
        }
    }
}

struct SearchView: View {
    @Environment(PlayerStore.self) private var player
    @State private var query = ""
    @State private var model = SearchModel()
    @State private var retry = 0
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    StatusCard(title: "今天想听什么？", message: "输入歌名、歌手或专辑，同时搜索网易云与酷我。", symbol: "magnifyingglass")
                } else {
                    if !model.message.isEmpty {
                        Text(model.message).font(.subheadline).foregroundStyle(RoomTheme.coral)
                        Button("重试搜索") { retry += 1 }.frame(minHeight: 44)
                    }
                    if let artist = model.artist {
                        NavigationLink { ArtistDetailView(artist: artist) } label: {
                            HStack(spacing: 14) {
                                Artwork(url: artist.coverUrl, size: 64).clipShape(Circle())
                                VStack(alignment: .leading, spacing: 5) {
                                    Text("歌手").font(.caption).foregroundStyle(RoomTheme.mint)
                                    Text(artist.name).font(.headline).foregroundStyle(.primary).lineLimit(1)
                                    Text("查看热门歌曲").font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Image(systemName: "arrow.right.circle.fill").foregroundStyle(RoomTheme.mint)
                            }.padding(16).background(RoomTheme.mint.opacity(0.08), in: RoundedRectangle(cornerRadius: 22))
                                .overlay(RoundedRectangle(cornerRadius: 22).stroke(RoomTheme.mint.opacity(0.2)))
                        }.buttonStyle(.plain)
                    }
                    if !model.tracks.isEmpty {
                        Text("\(model.tracks.count) 首歌曲 · 点歌将替换当前队列").font(.caption).foregroundStyle(.secondary)
                        TrackList(tracks: model.tracks)
                    } else if model.artist == nil && model.hasSearched && !model.isLoading && model.message.isEmpty {
                        StatusCard(title: "没有找到相关音乐", message: "试试更短的歌名，或换一个歌手。", symbol: "magnifyingglass")
                    }
                    if model.isLoading { ProgressView("正在搜索…").frame(maxWidth: .infinity).padding() }
                    else if model.hasMore && !model.tracks.isEmpty {
                        Button("加载更多") { Task { await model.loadMore(music: player.music) } }
                            .frame(maxWidth: .infinity, minHeight: 48)
                    }
                }
            }.padding(20).frame(maxWidth: 720).frame(maxWidth: .infinity)
        }.roomPage().navigationTitle("搜索")
            .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "歌曲、歌手或专辑")
            .autocorrectionDisabled()
            .task(id: "\(query)|\(retry)") { await model.search(query, music: player.music, onSearch: { player.radio.search($0); player.persist() }) }
    }
}
