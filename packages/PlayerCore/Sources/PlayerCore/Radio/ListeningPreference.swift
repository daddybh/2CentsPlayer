import Foundation

public struct ListeningPreference: Sendable {
    public var affinity = 0.0
    public var intent = 0.0
    public var fatigue = 0.0
    public var adjustment: Int { Int(affinity + intent - fatigue) }
    public var prompt: String { "喜爱=\(Int(affinity)) 当前兴趣=\(Int(intent)) 疲劳=\(Int(fatigue))（启发式分数，非概率）" }
}

extension TasteProfile {
    public func preference(for track: Track, now: Int64) -> ListeningPreference {
        let evidence = ((memory?.today ?? []) + (memory?.summaries ?? [])).filter { $0.lastMs <= now }
        let song = evidence.filter { "\($0.subject.normalizedForMatch)::\($0.artist.radioArtistKey.normalizedForMatch)" == track.radioStableKey }
        func decay(_ time: Int64, _ halfHours: Double) -> Double { exp(-log(2) * Double(max(0, now - time)) / (halfHours * 3_600_000)) }
        let reset = song.filter { $0.kind == "undoNegative" || $0.kind == "REPLAY_POSITIVE" }.map(\.lastMs).max() ?? Int64.min
        let times = Set(song.filter { $0.kind == "REPLAY_POSITIVE" }.map(\.lastMs)).sorted()
        let gaps = zip(times, times.dropFirst()).map { min(48, max(0.5, Double($1 - $0) / 3_600_000)) }
        let fatigueHours = (6 * 5 + gaps.reduce(0, +)) / Double(5 + gaps.count)
        var result = ListeningPreference()
        for event in song {
            let strength = log(1 + Double(min(20, event.count))) / log(2)
            switch event.kind {
            case "STRONG_POSITIVE": result.affinity += 16 * decay(event.lastMs, 24 * 90) * strength
            case "REPLAY_POSITIVE": result.affinity += 20 * decay(event.lastMs, 24 * 14) * strength
            case "POSITIVE": result.affinity += 5 * decay(event.lastMs, 24 * 7) * strength
            default: break
            }
            if event.lastMs > reset {
                if event.kind == "play" { result.fatigue += 16 * decay(event.lastMs, fatigueHours) * strength }
                if event.kind == "MILD_NEGATIVE" {
                    let weight: Double = event.stage == "early" ? 28 : event.stage == "late" ? 2 : event.stage == "middle" ? 12 : 8
                    result.fatigue += weight * decay(event.lastMs, fatigueHours) * strength
                }
            }
        }
        for event in evidence {
            if event.kind == "search" && (event.subject.lowercased() == track.artist.lowercased() || event.subject.lowercased() == track.title.lowercased()) { result.intent += 10 * decay(event.lastMs, 6) }
            if event.artist.radioArtistKey == track.artist.radioArtistKey && ["STRONG_POSITIVE", "REPLAY_POSITIVE", "POSITIVE"].contains(event.kind) {
                result.intent += (event.kind == "REPLAY_POSITIVE" ? 12 : 4) * decay(event.lastMs, 6)
            }
        }
        result.affinity = min(35, result.affinity); result.intent = min(25, result.intent); result.fatigue = min(60, result.fatigue)
        return result
    }
}
