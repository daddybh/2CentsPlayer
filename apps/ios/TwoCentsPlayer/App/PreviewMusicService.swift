#if DEBUG
import Foundation
import PlayerCore

/// Deterministic, offline UI-test data. Enabled only by an explicit Debug launch argument.
struct PreviewMusicService: MusicServing {
    static let tracks = [
        Track(sourceId: "test-1", title: "午后旋律", artist: "2Cents Studio", album: "听音室", durationMs: 30_000),
        Track(source: .kuwo, sourceId: "test-2", title: "夜色漫步", artist: "Listening Room", album: "城市", durationMs: 30_000)
    ]
    func search(_ keyword: String, offsets: [TrackSource: Int], sources: Set<TrackSource>) async throws -> SearchPage {
        SearchPage(tracks: Self.tracks, nextOffsets: [:], hasMore: [])
    }
    func searchArtists(_ keyword: String) async throws -> [MusicArtist] { try await popularArtists() }
    func popularArtists() async throws -> [MusicArtist] {
        [MusicArtist(id: "9", name: "2Cents Studio", coverUrl: "", rank: 1),
         MusicArtist(id: "2", name: "Listening Room", coverUrl: "", rank: 2)]
    }
    func artistTracks(id: String) async throws -> [Track] { Self.tracks }
    func charts() async throws -> [MusicChart] {
        [MusicChart(id: "test-chart", name: "听音室热歌榜", coverUrl: "", description: "离线测试榜单", updateFrequency: "每日更新", trackCount: 2, category: .official)]
    }
    func chartTracks(id: String) async throws -> [Track] { Self.tracks }
    func resolve(_ track: Track) async throws -> Track {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("two-cents-test-tone.wav")
        if !FileManager.default.fileExists(atPath: url.path) {
            let rate = 8_000
            let count = rate * 30
            var data = Data()
            func text(_ string: String) { data.append(contentsOf: string.utf8) }
            func u32(_ value: UInt32) { var value = value.littleEndian; withUnsafeBytes(of: &value) { data.append(contentsOf: $0) } }
            func u16(_ value: UInt16) { var value = value.littleEndian; withUnsafeBytes(of: &value) { data.append(contentsOf: $0) } }
            text("RIFF"); u32(UInt32(36 + count * 2)); text("WAVEfmt "); u32(16)
            u16(1); u16(1); u32(UInt32(rate)); u32(UInt32(rate * 2)); u16(2); u16(16)
            text("data"); u32(UInt32(count * 2))
            for sample in 0..<count {
                let value = Int16(sin(Double(sample) * 2 * .pi * 220 / Double(rate)) * 200)
                u16(UInt16(bitPattern: value))
            }
            try data.write(to: url, options: .atomic)
        }
        var copy = track
        copy.audioUrl = url.absoluteString
        return copy
    }
    func lyrics(_ track: Track) async throws -> String { "[00:00.00]给生活，一点旋律\n[00:08.00]慢下来，听一首喜欢的歌\n[00:16.00]让音乐陪你走过今天" }
    func similar(to track: Track) async throws -> [Track] { Self.tracks.filter { $0.id != track.id } }
}
#endif
