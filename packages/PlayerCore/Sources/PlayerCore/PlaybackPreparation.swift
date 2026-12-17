import Foundation

public struct PreparedTrack: Sendable {
    public var track: Track
    public var catalogDurationMs: Int
}

public struct PlaybackCandidate: Sendable {
    public let original: Track
    public let prepared: PreparedTrack?
    public let errorMessage: String?
}

/// URL leases are in-memory only. Prefetch and foreground selection share the same resolution.
public actor PlaybackPreparation {
    private struct Lease { let value: PreparedTrack; let resolvedAt: Int64 }
    private struct Flight { let id: UUID; let task: Task<PreparedTrack, Error> }
    private let music: any MusicServing
    private let clock: @Sendable () -> Int64
    private let ttl: Int64
    private var leases: [String: Lease] = [:]
    private var flights: [String: Flight] = [:]
    private var order: [String] = []
    public init(music: any MusicServing, ttlMs: Int64 = 300_000, clock: @escaping @Sendable () -> Int64 = { RadioClock.nowMs }) {
        self.music = music; ttl = ttlMs; self.clock = clock
    }
    deinit { flights.values.forEach { $0.task.cancel() } }

    public func prepare(_ track: Track, force: Bool = false) async throws -> PreparedTrack {
        try Task.checkCancellation()
        if force { invalidate(track.id) }
        if let lease = leases[track.id], clock() >= lease.resolvedAt, clock() - lease.resolvedAt < ttl {
            touch(track.id)
            return PreparedTrack(track: lease.value.track.mergingMetadata(from: track), catalogDurationMs: max(track.durationMs, lease.value.catalogDurationMs))
        }
        let flight: Flight
        if let running = flights[track.id] { flight = running }
        else {
            let id = UUID(), music = self.music
            let task = Task {
                let resolved = try await music.resolve(track.withoutStream)
                try Task.checkCancellation()
                guard let url = URL(string: resolved.audioUrl), ["http", "https", "file"].contains(url.scheme ?? "") else {
                    throw PlayerError.message("“\(track.title)”暂无可播放音源")
                }
                return PreparedTrack(track: resolved, catalogDurationMs: track.durationMs)
            }
            flight = Flight(id: id, task: task); flights[track.id] = flight
        }
        do {
            let value = try await flight.task.value
            if flights[track.id]?.id == flight.id {
                leases[track.id] = Lease(value: value, resolvedAt: clock()); flights.removeValue(forKey: track.id)
                touch(track.id)
                while order.count > 128 { leases.removeValue(forKey: order.removeFirst()) }
            }
            try Task.checkCancellation()
            return value
        } catch {
            if flights[track.id]?.id == flight.id { flights.removeValue(forKey: track.id) }
            throw error
        }
    }
    /// Stable queue order is retained even if the third request finishes before the first.
    public func window(_ tracks: [Track], forceFirst: Bool = false) async throws -> [PlaybackCandidate] {
        try await withThrowingTaskGroup(of: (Int, PlaybackCandidate).self) { group in
            for (index, track) in tracks.prefix(3).enumerated() {
                group.addTask {
                    do { return (index, PlaybackCandidate(original: track, prepared: try await self.prepare(track, force: forceFirst && index == 0), errorMessage: nil)) }
                    catch { try rethrowRadioCancellation(error); return (index, PlaybackCandidate(original: track, prepared: nil, errorMessage: error.localizedDescription)) }
                }
            }
            var results: [(Int, PlaybackCandidate)] = []
            for try await value in group { results.append(value) }
            try Task.checkCancellation()
            return results.sorted { $0.0 < $1.0 }.map(\.1)
        }
    }
    /// Resolves up to 3 tracks concurrently and returns as soon as the earliest track `i` succeeds
    /// and all tracks `0..<i` have failed, without waiting for slower trailing backup tracks.
    public func firstPlayable(_ tracks: [Track], forceFirst: Bool = false) async throws -> [PlaybackCandidate] {
        try Task.checkCancellation()
        let slice = Array(tracks.prefix(3))
        guard !slice.isEmpty else { return [] }
        let stream = AsyncThrowingStream<(Int, PlaybackCandidate), Error> { continuation in
            let waiters = slice.enumerated().map { index, track in
                Task {
                    do {
                        let prepared = try await self.prepare(track, force: forceFirst && index == 0)
                        continuation.yield((index, PlaybackCandidate(original: track, prepared: prepared, errorMessage: nil)))
                    } catch {
                        if error is CancellationError {
                            continuation.finish(throwing: error)
                        } else {
                            continuation.yield((index, PlaybackCandidate(original: track, prepared: nil, errorMessage: error.localizedDescription)))
                        }
                    }
                }
            }
            continuation.onTermination = { _ in
                waiters.forEach { $0.cancel() }
            }
        }
        var settled: [Int: PlaybackCandidate] = [:]
        var nextRequired = 0
        for try await (index, candidate) in stream {
            try Task.checkCancellation()
            settled[index] = candidate
            while let current = settled[nextRequired] {
                if current.prepared != nil {
                    return (0...nextRequired).compactMap { settled[$0] }
                }
                nextRequired += 1
                if nextRequired == slice.count {
                    return (0..<slice.count).compactMap { settled[$0] }
                }
            }
        }
        try Task.checkCancellation()
        return (0..<slice.count).compactMap { settled[$0] }
    }
    public func invalidate(_ id: String) {
        leases.removeValue(forKey: id); order.removeAll { $0 == id }
        flights.removeValue(forKey: id)?.task.cancel()
    }
    public func retainRequests(for ids: Set<String>) {
        for id in Array(flights.keys) where !ids.contains(id) { flights.removeValue(forKey: id)?.task.cancel() }
    }
    private func touch(_ id: String) { order.removeAll { $0 == id }; order.append(id) }
}
