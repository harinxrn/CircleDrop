import Foundation

public struct HttpRequest: Sendable, Equatable {
    public let method: String
    public let path: String
    public let query: [String: String]
    public let headers: [String: String]
    public let body: Data

    public init(method: String, path: String, query: [String: String] = [:], headers: [String: String] = [:], body: Data = Data()) {
        self.method = method
        self.path = path
        self.query = query
        self.headers = headers
        self.body = body
    }

    public static func parse(_ raw: Data) -> HttpRequest? {
        let separator = Data("\r\n\r\n".utf8)
        guard let range = raw.range(of: separator) else { return nil }
        guard let headerBlock = String(data: raw[..<range.lowerBound], encoding: .utf8) else { return nil }
        let lines = headerBlock.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else { return nil }
        let parts = requestLine.split(separator: " ", maxSplits: 2)
        guard parts.count >= 2 else { return nil }

        let method = String(parts[0]).uppercased()
        let rawTarget = String(parts[1])
        let targetParts = rawTarget.split(separator: "?", maxSplits: 1)
        let path = String(targetParts[0])
        var query: [String: String] = [:]
        if targetParts.count == 2 {
            for pair in targetParts[1].split(separator: "&") {
                let kv = pair.split(separator: "=", maxSplits: 1)
                let key = String(kv[0]).removingPercentEncoding ?? String(kv[0])
                let val = kv.count == 2 ? (String(kv[1]).removingPercentEncoding ?? String(kv[1])) : ""
                query[key] = val
            }
        }

        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            if let idx = line.firstIndex(of: ":") {
                let k = line[..<idx].trimmingCharacters(in: .whitespaces).lowercased()
                let v = line[line.index(after: idx)...].trimmingCharacters(in: .whitespaces)
                headers[k] = v
            }
        }

        let body = Data(raw[range.upperBound...])
        return HttpRequest(method: method, path: path, query: query, headers: headers, body: body)
    }

    public func serialize(host: String) -> Data {
        var target = path
        if !query.isEmpty {
            let qs = query.sorted(by: { $0.key < $1.key }).map { k, v in
                let ek = k.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? k
                let ev = v.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? v
                return "\(ek)=\(ev)"
            }.joined(separator: "&")
            target += "?\(qs)"
        }
        var lines = [
            "\(method) \(target) HTTP/1.1",
            "Host: \(host)",
            "Connection: close",
            "Content-Length: \(body.count)",
        ]
        for (k, v) in headers {
            if k.lowercased() == "content-length" || k.lowercased() == "host" || k.lowercased() == "connection" {
                continue
            }
            lines.append("\(k): \(v)")
        }
        var out = Data((lines.joined(separator: "\r\n") + "\r\n\r\n").utf8)
        out.append(body)
        return out
    }
}

public struct HttpResponse: Sendable, Equatable, Error {
    public let status: Int
    public let reason: String
    public let contentType: String
    public let body: Data

    public init(status: Int, reason: String, contentType: String, body: Data) {
        self.status = status
        self.reason = reason
        self.contentType = contentType
        self.body = body
    }

    public static func text(_ status: Int, _ reason: String, _ message: String) -> HttpResponse {
        HttpResponse(status: status, reason: reason, contentType: "text/plain; charset=utf-8", body: Data(message.utf8))
    }

    public static func json<T: Encodable>(_ status: Int, _ reason: String, _ value: T) -> HttpResponse {
        let data = (try? JSONEncoder().encode(value)) ?? Data("{}".utf8)
        return HttpResponse(status: status, reason: reason, contentType: "application/json", body: data)
    }

    public func serialize() -> Data {
        let header = "HTTP/1.1 \(status) \(reason)\r\nContent-Type: \(contentType)\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
        var out = Data(header.utf8)
        out.append(body)
        return out
    }

    public static func parse(_ raw: Data) -> HttpResponse? {
        let separator = Data("\r\n\r\n".utf8)
        guard let range = raw.range(of: separator) else { return nil }
        guard let headerBlock = String(data: raw[..<range.lowerBound], encoding: .utf8) else { return nil }
        let lines = headerBlock.components(separatedBy: "\r\n")
        guard let statusLine = lines.first else { return nil }
        let parts = statusLine.split(separator: " ", maxSplits: 2)
        guard parts.count >= 2, let code = Int(parts[1]) else { return nil }
        let reason = parts.count >= 3 ? String(parts[2]) : ""
        var contentType = "application/octet-stream"
        for line in lines.dropFirst() {
            if let idx = line.firstIndex(of: ":") {
                let k = line[..<idx].trimmingCharacters(in: .whitespaces).lowercased()
                if k == "content-type" {
                    contentType = line[line.index(after: idx)...].trimmingCharacters(in: .whitespaces)
                }
            }
        }
        return HttpResponse(status: code, reason: reason, contentType: contentType, body: Data(raw[range.upperBound...]))
    }

    /// Returns true once HTTP headers and all declared Content-Length bytes have arrived.
    public static func isCompleteMessage(_ raw: Data) -> Bool {
        let separator = Data("\r\n\r\n".utf8)
        guard let range = raw.range(of: separator) else { return false }
        guard let headerBlock = String(data: raw[..<range.lowerBound], encoding: .utf8) else { return false }
        for line in headerBlock.components(separatedBy: "\r\n").dropFirst() {
            if line.lowercased().hasPrefix("content-length:") {
                let val = line.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)
                if let expected = Int(val) {
                    return (raw.count - range.upperBound) >= expected
                }
            }
        }
        return false
    }
}
