import Foundation
import CommonCrypto
import CryptoKit

enum NeteaseCrypto {
    static func encrypt(path: String, payload: String) throws -> String {
        let digestInput = Data("nobody\(path)use\(payload)md5forencrypt".utf8)
        // MD5 is required by this provider's wire protocol; it is not used for credential storage.
        let digest = Insecure.MD5.hash(data: digestInput)
        let hash = digest.map { String(format: "%02x", $0) }.joined()
        let input = Data("\(path)-36cd479b6b5-\(payload)-36cd479b6b5-\(hash)".utf8)
        let key = Data("e82ckenh8dichen8".utf8)
        var output = Data(count: input.count + kCCBlockSizeAES128)
        var length = 0
        let capacity = output.count
        let status = output.withUnsafeMutableBytes { out in
            input.withUnsafeBytes { bytes in
                key.withUnsafeBytes { keyBytes in
                    CCCrypt(CCOperation(kCCEncrypt), CCAlgorithm(kCCAlgorithmAES),
                            CCOptions(kCCOptionECBMode | kCCOptionPKCS7Padding), keyBytes.baseAddress, key.count,
                            nil, bytes.baseAddress, input.count, out.baseAddress, capacity, &length)
                }
            }
        }
        guard status == kCCSuccess else { throw PlayerError.message("音源请求编码失败") }
        return output.prefix(length).map { String(format: "%02x", $0) }.joined()
    }
}
