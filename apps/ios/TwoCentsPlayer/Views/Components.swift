import SwiftUI
import PlayerCore

enum RoomTheme {
    static let background = Color(red: 11/255, green: 9/255, blue: 18/255)
    static let surface = Color(red: 25/255, green: 22/255, blue: 36/255)
    static let mint = Color(red: 112/255, green: 229/255, blue: 181/255)
    static let lavender = Color(red: 183/255, green: 163/255, blue: 255/255)
    static let coral = Color(red: 1, green: 138/255, blue: 122/255)
}

extension View {
    func roomCard() -> some View {
        padding(20).background(RoomTheme.surface, in: RoundedRectangle(cornerRadius: 24))
            .overlay(RoundedRectangle(cornerRadius: 24).strokeBorder(.white.opacity(0.07)))
    }
    func roomPage() -> some View {
        frame(maxWidth: .infinity, maxHeight: .infinity).background(RoomTheme.background)
    }
}

struct Artwork: View {
    let url: String
    var size: CGFloat = 52
    var body: some View {
        AsyncImage(url: URL(string: url)) { image in image.resizable().scaledToFill() } placeholder: {
            ZStack {
                LinearGradient(colors: [RoomTheme.lavender.opacity(0.3), RoomTheme.surface], startPoint: .topLeading, endPoint: .bottomTrailing)
                Image(systemName: "music.note").font(.system(size: size * 0.3)).foregroundStyle(RoomTheme.lavender)
            }
        }
        .frame(width: size, height: size).clipShape(RoundedRectangle(cornerRadius: min(24, size * 0.18)))
        .accessibilityHidden(true)
    }
}

struct IconButton: View {
    let title: String
    let symbol: String
    var color: Color = .primary
    var action: () -> Void
    var body: some View {
        Button(action: action) { Image(systemName: symbol).font(.title3).frame(minWidth: 48, minHeight: 48).contentShape(Rectangle()) }
            .buttonStyle(.plain).foregroundStyle(color).accessibilityLabel(title)
    }
}

struct TrackRow: View {
    @Environment(PlayerStore.self) private var player
    let track: Track
    let action: () -> Void
    var body: some View {
        HStack(spacing: 8) {
            Button(action: action) {
                HStack(spacing: 12) {
                    Artwork(url: track.coverUrl)
                    VStack(alignment: .leading, spacing: 5) {
                        Text(track.title).font(.body.weight(.medium)).foregroundStyle(player.current?.id == track.id ? RoomTheme.mint : .white).lineLimit(2)
                        Text("\(track.artist) · \(track.source.label)").font(.caption).foregroundStyle(.secondary).lineLimit(2)
                    }
                    Spacer(minLength: 0)
                    if player.current?.id == track.id { Image(systemName: "waveform").foregroundStyle(RoomTheme.mint) }
                }.frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, 8).contentShape(Rectangle())
            }.buttonStyle(.plain).accessibilityLabel("播放 \(track.title)，\(track.artist)")
            IconButton(title: player.isFavorite(track) ? "取消收藏 \(track.title)" : "收藏 \(track.title)",
                       symbol: player.isFavorite(track) ? "heart.fill" : "heart", color: player.isFavorite(track) ? RoomTheme.coral : .secondary) {
                player.toggleFavorite(track)
            }
        }
    }
}

struct TrackList: View {
    @Environment(PlayerStore.self) private var player
    let tracks: [Track]
    var body: some View {
        LazyVStack(spacing: 0) {
            ForEach(tracks) { track in TrackRow(track: track) { player.play(tracks, startingAt: track) } }
        }
    }
}

struct StatusCard: View {
    let title: String
    let message: String
    var symbol = "music.note"
    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: symbol).font(.largeTitle).foregroundStyle(RoomTheme.lavender)
            Text(title).font(.headline)
            Text(message).font(.subheadline).foregroundStyle(.secondary).multilineTextAlignment(.center)
        }.frame(maxWidth: .infinity).padding(.vertical, 30).padding(.horizontal, 20)
    }
}

func clockText(_ seconds: Double) -> String {
    guard seconds.isFinite else { return "0:00" }
    let value = Int(max(0, seconds))
    return String(format: "%d:%02d", value / 60, value % 60)
}
