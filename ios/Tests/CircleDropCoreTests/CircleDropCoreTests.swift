import CircleDropCore
import Foundation
import XCTest
#if canImport(CryptoKit)
import CryptoKit
#endif

final class CircleDropCoreTests: XCTestCase {
    func testHexAndConstantTimeHelpers() {
        let raw = Data([0xDE, 0xAD, 0xBE, 0xEF])
        XCTAssertEqual(HexCodec.encodeUpper(raw), "DEADBEEF")
        XCTAssertEqual(HexCodec.encodeLower(raw), "deadbeef")
        XCTAssertTrue(HexCodec.secretEquals("194672", "194672"))
        XCTAssertFalse(HexCodec.secretEquals("194672", "194673"))
        XCTAssertFalse(HexCodec.secretEquals("194672", "19467"))

        let valid64 = String(repeating: "A1", count: 32)
        XCTAssertNotNil(HexCodec.parseSha256(valid64))
        XCTAssertNil(HexCodec.parseSha256("short"))
        XCTAssertEqual(HexCodec.shortFingerprint(valid64), "A1A1A1A1")
    }

    func testFileSanitizerAndFormatting() {
        XCTAssertEqual(FileSanitizer.sanitizeFileName("../../etc/passwd"), "passwd")
        XCTAssertEqual(FileSanitizer.sanitizeFileName("...hidden.txt"), "hidden.txt")
        XCTAssertEqual(FileSanitizer.sanitizeFileName("a:b*c?d.pdf"), "abcd.pdf")
        XCTAssertEqual(FileSanitizer.middleEllipsize("Kochi_sunrise_2026_4K_master.mov", maxChars: 24), "Kochi_sunr..._master.mov")
        XCTAssertEqual(FileSanitizer.formatBytes(512), "512 B")
        XCTAssertEqual(FileSanitizer.formatBytes(1_572_864), "1.5 MB")
        XCTAssertEqual(FileSanitizer.formatEta(seconds: 4), "4s left")
        XCTAssertEqual(FileSanitizer.formatEta(seconds: 125), "2m 5s left")
    }

    func testHttpWireRoundTrip() {
        let req = HttpRequest(
            method: "POST",
            path: CircleDropProtocol.pathUpload,
            query: ["sessionId": "abc", "fileId": "f1", "token": "tok"],
            headers: ["Content-Type": "application/octet-stream"],
            body: Data("hello".utf8)
        )
        let raw = req.serialize(host: "192.168.1.42:53317")
        let parsed = HttpRequest.parse(raw)
        XCTAssertEqual(parsed?.method, "POST")
        XCTAssertEqual(parsed?.path, CircleDropProtocol.pathUpload)
        XCTAssertEqual(parsed?.query["sessionId"], "abc")
        XCTAssertEqual(parsed?.query["token"], "tok")
        XCTAssertEqual(parsed?.body, Data("hello".utf8))

        let resp = HttpResponse.text(200, "OK", "Uploaded")
        let parsedResp = HttpResponse.parse(resp.serialize())
        XCTAssertEqual(parsedResp?.status, 200)
        XCTAssertEqual(parsedResp?.body, Data("Uploaded".utf8))

        // Strict query encoding escapes &, =, +
        XCTAssertEqual(HttpRequest.encodeQueryComponent("a&b=c+d"), "a%26b%3Dc%2Bd")
    }

    func testChunkedBodyDecoder() throws {
        let wire = Data("5\r\nHello\r\n7\r\n, world\r\n0\r\n\r\n".utf8)
        XCTAssertEqual(ChunkedBodyDecoder.decodeComplete(wire), Data("Hello, world".utf8))

        // Incremental byte-by-byte delivery
        let dec = ChunkedBodyDecoder()
        var out = Data()
        for b in wire {
            try dec.feed(Data([b])) { out.append($0) }
        }
        XCTAssertTrue(dec.isFinished)
        XCTAssertFalse(dec.isFailed)
        XCTAssertEqual(out, Data("Hello, world".utf8))
    }

    func testPinRateLimiter() {
        let limiter = PinRateLimiter()
        let ip = "192.168.1.42"
        let t0 = Date()
        for _ in 0..<(PinRateLimiter.maxFailures - 1) {
            XCTAssertFalse(limiter.recordFailure(ip: ip, now: t0))
            XCTAssertFalse(limiter.isLocked(ip: ip, now: t0))
        }
        // 5th failure triggers 5-minute lockout
        XCTAssertTrue(limiter.recordFailure(ip: ip, now: t0))
        XCTAssertTrue(limiter.isLocked(ip: ip, now: t0.addingTimeInterval(60)))
        XCTAssertFalse(limiter.isLocked(ip: ip, now: t0.addingTimeInterval(PinRateLimiter.lockoutDuration)))

        // Other IP unaffected
        XCTAssertFalse(limiter.isLocked(ip: "192.168.1.99", now: t0))

        // Success resets counter
        limiter.recordFailure(ip: ip, now: t0)
        limiter.recordSuccess(ip: ip)
        XCTAssertFalse(limiter.isLocked(ip: ip, now: t0))
    }

    func testClipboardSecurityPolicy() {
        let policy = ClipboardPolicy()
        let trustedFP = String(repeating: "11", count: 32)
        let unknownFP = String(repeating: "22", count: 32)
        let blockedFP = String(repeating: "33", count: 32)
        let now = Date()

        let ok = policy.authorizeAndParse(
            sourceIP: "192.168.1.10",
            clientFingerprint: trustedFP,
            body: Data("Meet at the ferry at 9:30.".utf8),
            isBlocked: { $0 == blockedFP },
            trustedAlias: { $0 == trustedFP ? "My Laptop" : nil },
            now: now
        )
        if case .success(let (alias, text)) = ok {
            XCTAssertEqual(alias, "My Laptop")
            XCTAssertEqual(text, "Meet at the ferry at 9:30.")
        } else {
            XCTFail("Expected trusted clipboard to succeed")
        }

        // Missing cert -> 401
        if case .failure(let r) = policy.authorizeAndParse(
            sourceIP: "192.168.1.10",
            clientFingerprint: nil,
            body: Data("hi".utf8),
            isBlocked: { _ in false },
            trustedAlias: { _ in "X" },
            now: now
        ) {
            XCTAssertEqual(r.status, 401)
        } else {
            XCTFail("Expected 401 without client cert")
        }

        // Blocked -> 403
        if case .failure(let r) = policy.authorizeAndParse(
            sourceIP: "192.168.1.10",
            clientFingerprint: blockedFP,
            body: Data("hi".utf8),
            isBlocked: { $0 == blockedFP },
            trustedAlias: { _ in "Blocked" },
            now: now
        ) {
            XCTAssertEqual(r.status, 403)
        } else {
            XCTFail("Expected 403 for blocked sender")
        }

        // Unknown -> 403
        if case .failure(let r) = policy.authorizeAndParse(
            sourceIP: "192.168.1.10",
            clientFingerprint: unknownFP,
            body: Data("hi".utf8),
            isBlocked: { _ in false },
            trustedAlias: { $0 == trustedFP ? "My Laptop" : nil },
            now: now
        ) {
            XCTAssertEqual(r.status, 403)
        } else {
            XCTFail("Expected 403 for untrusted sender")
        }

        // Oversize -> 413
        let big = Data(repeating: 0x61, count: ClipboardPolicy.maxBytes + 1)
        if case .failure(let r) = ClipboardPolicy.validateBytes(big) {
            XCTAssertEqual(r.status, 413)
        } else {
            XCTFail("Expected 413 for >64KB payload")
        }
    }

    #if canImport(CryptoKit)
    func testX509SelfSignedCertificateAndFingerprint() throws {
        let key = P256.Signing.PrivateKey()
        let der = try X509DerBuilder.buildSelfSignedCertificateDER(commonName: "iPhone", privateKey: key)
        XCTAssertEqual(der.first, 0x30, "X.509 DER must start with ASN.1 SEQUENCE tag")
        let fp = X509DerBuilder.sha256FingerprintUpper(der)
        XCTAssertEqual(fp.count, 64)
        XCTAssertNotNil(HexCodec.parseSha256(fp))
    }

    func testCommitRevealPairingFlow() throws {
        let senderFP = String(repeating: "AA", count: 32)
        let receiverFP = String(repeating: "BB", count: 32)
        final class Box: @unchecked Sendable {
            var trusted: [(String, String)] = []
            var lastPending: PendingPairRequest?
        }
        let box = Box()

        let mgr = PairingSessionManager(
            receiverFingerprint: receiverFP,
            aliasProvider: { "iPhone" },
            onTrustRecorded: { fp, alias in box.trusted.append((fp, alias)) },
            onPendingChanged: { req in box.lastPending = req }
        )

        let senderNonce = Data(repeating: 0x42, count: 32)
        let senderNonceHex = HexCodec.encodeUpper(senderNonce)
        let commitHex = PairingCrypto.makeCommitment(senderNonceBytes: senderNonce)

        let startBody = try JSONEncoder().encode(PairStartRequest(senderAlias: "My Laptop", senderCommit: commitHex))
        let startResp = mgr.handleStart(sourceIP: "192.168.1.42", clientFingerprint: senderFP, body: startBody)
        XCTAssertEqual(startResp.status, 200)
        let started = try JSONDecoder().decode(PairStartResponse.self, from: startResp.body)

        let revealBody = try JSONEncoder().encode(PairRevealRequest(pairId: started.pairId, senderNonce: senderNonceHex))
        let revealResp = mgr.handleReveal(sourceIP: "192.168.1.42", clientFingerprint: senderFP, body: revealBody)
        XCTAssertEqual(revealResp.status, 200)

        let expectedCode = PairingCrypto.deriveCompareCode(
            senderFingerprint: senderFP,
            receiverFingerprint: receiverFP,
            senderNonceHex: senderNonceHex,
            receiverNonceHex: started.receiverNonce,
            senderAlias: "My Laptop",
            receiverAlias: "iPhone"
        )
        XCTAssertEqual(box.lastPending?.compareCode, expectedCode)
        XCTAssertEqual(expectedCode.count, 6)

        // Receiver accepts first, then sender confirms -> accepted & trusted
        XCTAssertTrue(mgr.acceptPending(pairId: started.pairId))
        let confirmBody = try JSONEncoder().encode(PairConfirmRequest(pairId: started.pairId, action: "confirm"))
        let confirmResp = mgr.handleConfirm(sourceIP: "192.168.1.42", clientFingerprint: senderFP, body: confirmBody)
        XCTAssertEqual(confirmResp.status, 200)
        let status = try JSONDecoder().decode(PairStatusResponse.self, from: confirmResp.body)
        XCTAssertEqual(status.status, "accepted")
        XCTAssertEqual(box.trusted.count, 1)
        XCTAssertEqual(box.trusted.first?.0, senderFP)
    }
    #endif
}
