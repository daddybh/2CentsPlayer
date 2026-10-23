import Foundation
import CoreFoundation
import zlib

// Wire-compatible port of the Android provider protocol. These constants are
// protocol keys, not user credentials. Keep its golden vectors in sync.
enum KuwoCrypto {
    static func encryptQuery(_ query: String) -> String {
        let bytes = Array(query.utf8)
        let key = Array("ylzsxkwm".utf8).enumerated().reduce(UInt64(0)) { $0 | UInt64($1.element) << ($1.offset * 8) }
        var transformed = permute(ARRAY_PC1, key)
        var keys: [UInt64] = []
        let masks: [UInt64] = [0, 0x100001, 0x300003]
        for shift in ARRAY_LS {
            let mask = masks[shift]
            transformed = ((transformed & mask) << (28 - shift)) | ((transformed & ~mask) >> shift)
            keys.append(permute(ARRAY_PC2, transformed))
        }
        var result = Data()
        for block in 0...(bytes.count / 8) {
            var value: UInt64 = 0
            for i in 0..<8 where block * 8 + i < bytes.count { value |= UInt64(bytes[block * 8 + i]) << (i * 8) }
            let initial = permute(ARRAY_IP2, value)
            var left = initial & 0xffffffff
            var right = initial >> 32
            for key in keys {
                let expanded = permute(ARRAY_E, right) ^ key
                var sbox: UInt64 = 0
                for box in stride(from: 7, through: 0, by: -1) {
                    let index = Int((expanded >> (box * 8)) & 0xff)
                    sbox = (sbox << 4) | UInt64(MATRIX_N_S_BOX[box][index] & 0xf)
                }
                let next = (left ^ permute(ARRAY_P, sbox)) & 0xffffffff
                left = right
                right = next
            }
            let output = permute(ARRAY_IP1, (left << 32) | right)
            for i in 0..<8 { result.append(UInt8((output >> (i * 8)) & 0xff)) }
        }
        return result.base64EncodedString()
    }

    private static func permute(_ indexes: [Int], _ value: UInt64) -> UInt64 {
        var output: UInt64 = 0
        for (index, source) in indexes.enumerated() where source >= 0 {
            if value & (UInt64(1) << source) != 0 { output |= UInt64(1) << index }
        }
        return output
    }

    private static func xor(_ bytes: Data) -> Data {
        let key = Array("yeelion".utf8)
        return Data(bytes.enumerated().map { $0.element ^ key[$0.offset % key.count] })
    }

    static func lyricsParams(_ id: String) -> String {
        xor(Data("user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_\(id)&lrcx=1".utf8)).base64EncodedString()
    }

    static func decodeLyrics(_ payload: Data) throws -> String {
        guard payload.starts(with: Data("tp=content".utf8)),
              let range = payload.range(of: Data("\r\n\r\n".utf8)) else { return "" }
        let compressed = Data(payload[range.upperBound...])
        // A bounded buffer prevents malformed compressed responses from exhausting memory.
        var inflated = Data(count: 2 * 1024 * 1024)
        var count = uLongf(inflated.count)
        let status = inflated.withUnsafeMutableBytes { output in
            compressed.withUnsafeBytes { input in
                uncompress(output.bindMemory(to: Bytef.self).baseAddress, &count,
                           input.bindMemory(to: Bytef.self).baseAddress, uLong(compressed.count))
            }
        }
        guard status == Z_OK, let encoded = Data(base64Encoded: inflated.prefix(Int(count)), options: .ignoreUnknownCharacters) else {
            throw PlayerError.message("歌词解码失败")
        }
        let encoding = CFStringConvertEncodingToNSStringEncoding(CFStringEncoding(CFStringEncodings.GB_18030_2000.rawValue))
        return String(data: xor(encoded), encoding: String.Encoding(rawValue: encoding)) ?? ""
    }
    private static let ARRAY_LS: [Int] = [1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1]
    private static let ARRAY_E: [Int] = [31, 0, 1, 2, 3, 4, -1, -1, 3, 4, 5, 6, 7, 8, -1, -1, 7, 8, 9, 10, 11, 12, -1, -1, 11, 12, 13, 14, 15, 16, -1, -1, 15, 16, 17, 18, 19, 20, -1, -1, 19, 20, 21, 22, 23, 24, -1, -1, 23, 24, 25, 26, 27, 28, -1, -1, 27, 28, 29, 30, 31, 30, -1, -1]
    private static let ARRAY_IP1: [Int] = [39, 7, 47, 15, 55, 23, 63, 31, 38, 6, 46, 14, 54, 22, 62, 30, 37, 5, 45, 13, 53, 21, 61, 29, 36, 4, 44, 12, 52, 20, 60, 28, 35, 3, 43, 11, 51, 19, 59, 27, 34, 2, 42, 10, 50, 18, 58, 26, 33, 1, 41, 9, 49, 17, 57, 25, 32, 0, 40, 8, 48, 16, 56, 24]
    private static let ARRAY_IP2: [Int] = [57, 49, 41, 33, 25, 17, 9, 1, 59, 51, 43, 35, 27, 19, 11, 3, 61, 53, 45, 37, 29, 21, 13, 5, 63, 55, 47, 39, 31, 23, 15, 7, 56, 48, 40, 32, 24, 16, 8, 0, 58, 50, 42, 34, 26, 18, 10, 2, 60, 52, 44, 36, 28, 20, 12, 4, 62, 54, 46, 38, 30, 22, 14, 6]
    private static let ARRAY_P: [Int] = [15, 6, 19, 20, 28, 11, 27, 16, 0, 14, 22, 25, 4, 17, 30, 9, 1, 7, 23, 13, 31, 26, 2, 8, 18, 12, 29, 5, 21, 10, 3, 24]
    private static let ARRAY_PC1: [Int] = [56, 48, 40, 32, 24, 16, 8, 0, 57, 49, 41, 33, 25, 17, 9, 1, 58, 50, 42, 34, 26, 18, 10, 2, 59, 51, 43, 35, 62, 54, 46, 38, 30, 22, 14, 6, 61, 53, 45, 37, 29, 21, 13, 5, 60, 52, 44, 36, 28, 20, 12, 4, 27, 19, 11, 3]
    private static let ARRAY_PC2: [Int] = [13, 16, 10, 23, 0, 4, -1, -1, 2, 27, 14, 5, 20, 9, -1, -1, 22, 18, 11, 3, 25, 7, -1, -1, 15, 6, 26, 19, 12, 1, -1, -1, 40, 51, 30, 36, 46, 54, -1, -1, 29, 39, 50, 44, 32, 47, -1, -1, 43, 48, 38, 55, 33, 52, -1, -1, 45, 41, 49, 35, 28, 31, -1, -1]
    private static let MATRIX_N_S_BOX: [[Int]] = [
        [14, 4, 3, 15, 2, 13, 5, 3, 13, 14, 6, 9, 11, 2, 0, 5, 4, 1, 10, 12, 15, 6, 9, 10, 1, 8, 12, 7, 8, 11, 7, 0, 0, 15, 10, 5, 14, 4, 9, 10, 7, 8, 12, 3, 13, 1, 3, 6, 15, 12, 6, 11, 2, 9, 5, 0, 4, 2, 11, 14, 1, 7, 8, 13],
        [15, 0, 9, 5, 6, 10, 12, 9, 8, 7, 2, 12, 3, 13, 5, 2, 1, 14, 7, 8, 11, 4, 0, 3, 14, 11, 13, 6, 4, 1, 10, 15, 3, 13, 12, 11, 15, 3, 6, 0, 4, 10, 1, 7, 8, 4, 11, 14, 13, 8, 0, 6, 2, 15, 9, 5, 7, 1, 10, 12, 14, 2, 5, 9],
        [10, 13, 1, 11, 6, 8, 11, 5, 9, 4, 12, 2, 15, 3, 2, 14, 0, 6, 13, 1, 3, 15, 4, 10, 14, 9, 7, 12, 5, 0, 8, 7, 13, 1, 2, 4, 3, 6, 12, 11, 0, 13, 5, 14, 6, 8, 15, 2, 7, 10, 8, 15, 4, 9, 11, 5, 9, 0, 14, 3, 10, 7, 1, 12],
        [7, 10, 1, 15, 0, 12, 11, 5, 14, 9, 8, 3, 9, 7, 4, 8, 13, 6, 2, 1, 6, 11, 12, 2, 3, 0, 5, 14, 10, 13, 15, 4, 13, 3, 4, 9, 6, 10, 1, 12, 11, 0, 2, 5, 0, 13, 14, 2, 8, 15, 7, 4, 15, 1, 10, 7, 5, 6, 12, 11, 3, 8, 9, 14],
        [2, 4, 8, 15, 7, 10, 13, 6, 4, 1, 3, 12, 11, 7, 14, 0, 12, 2, 5, 9, 10, 13, 0, 3, 1, 11, 15, 5, 6, 8, 9, 14, 14, 11, 5, 6, 4, 1, 3, 10, 2, 12, 15, 0, 13, 2, 8, 5, 11, 8, 0, 15, 7, 14, 9, 4, 12, 7, 10, 9, 1, 13, 6, 3],
        [12, 9, 0, 7, 9, 2, 14, 1, 10, 15, 3, 4, 6, 12, 5, 11, 1, 14, 13, 0, 2, 8, 7, 13, 15, 5, 4, 10, 8, 3, 11, 6, 10, 4, 6, 11, 7, 9, 0, 6, 4, 2, 13, 1, 9, 15, 3, 8, 15, 3, 1, 14, 12, 5, 11, 0, 2, 12, 14, 7, 5, 10, 8, 13],
        [4, 1, 3, 10, 15, 12, 5, 0, 2, 11, 9, 6, 8, 7, 6, 9, 11, 4, 12, 15, 0, 3, 10, 5, 14, 13, 7, 8, 13, 14, 1, 2, 13, 6, 14, 9, 4, 1, 2, 14, 11, 13, 5, 0, 1, 10, 8, 3, 0, 11, 3, 5, 9, 4, 15, 2, 7, 8, 12, 15, 10, 7, 6, 12],
        [13, 7, 10, 0, 6, 9, 5, 15, 8, 4, 3, 10, 11, 14, 12, 5, 2, 11, 9, 6, 15, 12, 0, 3, 4, 1, 14, 13, 1, 2, 7, 8, 1, 2, 12, 15, 10, 4, 0, 3, 13, 14, 6, 9, 7, 8, 9, 6, 15, 1, 5, 12, 3, 10, 14, 5, 8, 7, 11, 0, 4, 13, 2, 11],
    ]
}
