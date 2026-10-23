import Foundation

public struct LyricLine: Identifiable, Equatable, Sendable {
    public let id: Int
    public let time: Double
    public let text: String
}

public struct LyricCredit: Identifiable, Equatable, Sendable {
    public var id: String { role + ":" + name }
    public let role: String
    public let name: String
}

public struct LyricsContent: Equatable, Sendable {
    public let raw: String
    public let credits: [LyricCredit]
    public let lines: [LyricLine]
    public let plainText: String
}

public enum Lyrics {
    public static func content(_ raw: String) -> LyricsContent {
        let parsed = parse(raw)
        let roles: Set<String> = ["作词", "作曲", "编曲", "制作人", "和声编写", "和声", "吉他", "贝斯", "鼓", "录音工程", "录音助理", "混音", "母带", "配唱制作人", "人声编辑", "监制"]
        var credits: [LyricCredit] = []
        var start = 0
        for line in parsed {
            guard let separator = line.text.firstIndex(where: { $0 == ":" || $0 == "：" }) else { break }
            let role = String(line.text[..<separator]).trimmed.replacingOccurrences(of: " ", with: "")
            let name = String(line.text[line.text.index(after: separator)...]).trimmed
            guard roles.contains(role), !name.isEmpty else { break }
            credits.append(LyricCredit(role: role, name: name)); start += 1
        }
        let lines = parsed.dropFirst(start).enumerated().map { LyricLine(id: $0.offset, time: $0.element.time, text: $0.element.text) }
        let plain = parsed.isEmpty ? raw.components(separatedBy: .newlines).filter {
            !$0.trimmingCharacters(in: .whitespaces).hasPrefix("[")
        }.joined(separator: "\n").trimmed : ""
        var seen = Set<String>()
        return LyricsContent(raw: raw, credits: Array(credits.filter { seen.insert($0.id).inserted }.prefix(4)), lines: lines, plainText: plain)
    }
    public static func parse(_ raw: String) -> [LyricLine] {
        let timestamp = try! NSRegularExpression(pattern: #"\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]"#)
        let offsetRegex = try! NSRegularExpression(pattern: #"\[offset:([+-]?\d+)\]"#, options: .caseInsensitive)
        let fullRange = NSRange(raw.startIndex..., in: raw)
        let offsetMatch = offsetRegex.firstMatch(in: raw, range: fullRange)
        let offset = offsetMatch.flatMap { Range($0.range(at: 1), in: raw) }.flatMap { Double(raw[$0]) } ?? 0
        var lines: [(Double, String)] = []
        for line in raw.components(separatedBy: .newlines) {
            let matches = timestamp.matches(in: line, range: NSRange(line.startIndex..., in: line))
            guard let last = matches.last, let end = Range(last.range, in: line)?.upperBound else { continue }
            let text = String(line[end...]).replacingOccurrences(of: #"<[^>]*>"#, with: "", options: .regularExpression)
                .trimmingCharacters(in: .whitespaces)
            guard !text.isEmpty else { continue }
            for match in matches {
                func group(_ n: Int) -> String { Range(match.range(at: n), in: line).map { String(line[$0]) } ?? "" }
                let time = (Double(group(1)) ?? 0) * 60 + (Double(group(2)) ?? 0) + (Double("0." + group(3)) ?? 0)
                lines.append((max(0, time + offset / 1000), text))
            }
        }
        return lines.enumerated().sorted { a, b in a.element.0 == b.element.0 ? a.offset < b.offset : a.element.0 < b.element.0 }
            .enumerated().map { LyricLine(id: $0.offset, time: $0.element.element.0, text: $0.element.element.1) }
    }

    public static func currentLine(in lines: [LyricLine], at time: Double) -> Int? {
        lines.lastIndex { $0.time <= time }
    }
}
