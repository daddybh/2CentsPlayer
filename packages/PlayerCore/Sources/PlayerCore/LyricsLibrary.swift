import Foundation

/// The same 20-song LRU capacity as Android; failures are never cached.
public actor LyricsLibrary {
    private let music: any MusicServing
    private let capacity: Int
    private var cache: [String: LyricsContent] = [:]
    private var order: [String] = []
    private var generation: [String: UUID] = [:]
    public init(music: any MusicServing, capacity: Int = 20) { self.music = music; self.capacity = max(1, capacity) }
    public func load(_ track: Track, force: Bool = false) async throws -> LyricsContent {
        try Task.checkCancellation()
        if !force, let content = cache[track.id] { touch(track.id); return content }
        if force { cache.removeValue(forKey: track.id) }
        let token = UUID(); generation[track.id] = token
        do {
            let raw = try await music.lyrics(track)
            try Task.checkCancellation()
            let content = Lyrics.content(raw)
            if generation[track.id] == token {
                generation.removeValue(forKey: track.id); cache[track.id] = content; touch(track.id)
                while order.count > capacity { cache.removeValue(forKey: order.removeFirst()) }
            }
            return content
        } catch {
            if generation[track.id] == token { generation.removeValue(forKey: track.id) }
            throw error
        }
    }
    private func touch(_ id: String) { order.removeAll { $0 == id }; order.append(id) }
}
