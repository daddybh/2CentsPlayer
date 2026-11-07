import Foundation

public protocol HTTPTransport: Sendable {
    func data(for request: URLRequest) async throws -> Data
}

public final class HTTPClient: HTTPTransport, @unchecked Sendable {
    private let session: URLSession
    public convenience init(session: URLSession? = nil) {
        self.init(session: session, requestTimeout: 15, resourceTimeout: 30)
    }
    public init(session: URLSession? = nil, requestTimeout: TimeInterval, resourceTimeout: TimeInterval) {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = requestTimeout
        config.timeoutIntervalForResource = resourceTimeout
        self.session = session ?? URLSession(configuration: config)
    }
    public func data(for request: URLRequest) async throws -> Data {
        let (data, response) = try await session.data(for: request)
        guard let response = response as? HTTPURLResponse, (200..<300).contains(response.statusCode) else {
            throw PlayerError.message("网络请求失败（HTTP \((response as? HTTPURLResponse)?.statusCode ?? 0)），请稍后重试")
        }
        guard data.count <= 8 * 1024 * 1024 else { throw PlayerError.message("服务返回的数据过大") }
        return data
    }
}

enum Requests {
    static func make(_ url: String, query: [String: String] = [:], form: [String: String]? = nil) throws -> URLRequest {
        guard var components = URLComponents(string: url) else { throw PlayerError.message("无效的服务地址") }
        if !query.isEmpty {
            components.queryItems = query.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
            // Query endpoints decode '+' as a space; preserve literal Base64 plus signs.
            components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        }
        guard let url = components.url else { throw PlayerError.message("无效的服务地址") }
        var request = URLRequest(url: url)
        request.setValue("Mozilla/5.0 AppleWebKit/537.36 Chrome/134.0.0.0 Safari/537.36", forHTTPHeaderField: "User-Agent")
        if url.host == "music.163.com" || url.host == "interface3.music.163.com" {
            request.setValue("https://music.163.com/", forHTTPHeaderField: "Referer")
            request.setValue("https://music.163.com", forHTTPHeaderField: "Origin")
            request.setValue("os=pc; appver=2.7.1.198277;" + (url.path.contains("/eapi/") ? " osver=; deviceId=pyncm!;" : ""), forHTTPHeaderField: "Cookie")
        }
        if let form {
            request.httpMethod = "POST"
            request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._~"))
            request.httpBody = form.sorted { $0.key < $1.key }.map {
                "\($0.key.addingPercentEncoding(withAllowedCharacters: allowed)!)=\($0.value.addingPercentEncoding(withAllowedCharacters: allowed)!)"
            }.joined(separator: "&").data(using: .utf8)
        }
        return request
    }

    static func json(_ data: Data) throws -> [String: Any] {
        guard let value = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw PlayerError.message("服务返回的数据格式异常")
        }
        return value
    }
}

extension Dictionary where Key == String, Value == Any {
    func string(_ key: String) -> String {
        if let string = self[key] as? String { return string }
        if let number = self[key] as? NSNumber { return number.stringValue }
        return ""
    }
    func int(_ key: String) -> Int { (self[key] as? NSNumber)?.intValue ?? Int(string(key)) ?? 0 }
    func object(_ key: String) -> [String: Any] { self[key] as? [String: Any] ?? [:] }
    func objects(_ key: String) -> [[String: Any]] { self[key] as? [[String: Any]] ?? [] }
}
