import Foundation

public enum RadioPromptLog {
    private static let lock = NSLock()
    public static func write(id: String, phase: String, body: Any) {
        lock.lock(); defer { lock.unlock() }
        do {
            let directory = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true).appendingPathComponent("radio_prompts", isDirectory: true)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let entry: [String: Any] = ["requestId": id, "timestampMs": RadioClock.nowMs, "phase": phase, "body": body]
            var data = try JSONSerialization.data(withJSONObject: entry, options: [.sortedKeys]); data.append(10)
            let file = directory.appendingPathComponent(id + ".jsonl")
            if !FileManager.default.fileExists(atPath: file.path) { FileManager.default.createFile(atPath: file.path, contents: nil) }
            let handle = try FileHandle(forWritingTo: file); defer { try? handle.close() }
            try handle.seekToEnd(); try handle.write(contentsOf: data)
            let files = try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey])
                .filter { $0.pathExtension == "jsonl" }.sorted { date($0) > date($1) }
            for (index, url) in files.enumerated() where index >= 500 || Date().timeIntervalSince(date(url)) > 7 * 86400 { try? FileManager.default.removeItem(at: url) }
        } catch { NSLog("Radio prompt log write failed: %@", String(describing: type(of: error))) }
    }
    private static func date(_ url: URL) -> Date { (try? url.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast }
}
