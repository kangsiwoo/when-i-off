import Foundation
import Testing
import UserNotifications
import WhenIOffKit
import WhenIOffRecorder

@testable import WhenIOff

@Suite("JSONFile")
struct JSONFileTests {
    struct Value: Codable, Equatable {
        var name: String
    }

    @Test func roundTripsAndReportsMissingAsNil() throws {
        let file = JSONFile<Value>(directory: try temporaryDirectory(), name: "value")
        #expect(try file.load() == nil)
        try file.save(Value(name: "a"))
        #expect(try file.load() == Value(name: "a"))
    }

    /// 형식이 맞지 않는 파일은 지우지 않고 옆으로 옮긴다 (ADR 0003 결과).
    @Test func unreadableFileIsMovedAsideNotDeleted() throws {
        let directory = try temporaryDirectory()
        let file = JSONFile<Value>(directory: directory, name: "value")
        try Data("{\"other\":1}".utf8).write(to: file.url)

        #expect(try file.load() == nil)
        #expect(!FileManager.default.fileExists(atPath: file.url.path))
        let moved = AppPaths.unreadableFiles(in: directory)
        #expect(moved.count == 1)
        #expect(moved[0].hasPrefix("value.unreadable-"))
    }

    @Test func outboxStateRoundTripsWithTripIds() throws {
        let directory = try temporaryDirectory()
        var outbox = try Outbox(store: FileOutboxStore(file: JSONFile(directory: directory, name: "outbox")))
        let key = TripKey(routeId: 1, leftHomeAt: Date(timeIntervalSince1970: 1_790_551_800.123))
        try outbox.enqueue(.createTrip(key, tripDate: LocalDate(key.leftHomeAt)), now: Date())
        let dispatch = try #require(try outbox.next(now: Date()))
        try outbox.complete(dispatch.entryId, .tripCreated(id: 31), now: Date())

        let reloaded = try Outbox(store: FileOutboxStore(file: JSONFile(directory: directory, name: "outbox")))
        #expect(reloaded.tripId(for: key) == 31)
        #expect(reloaded.state == outbox.state)
    }
}

@Suite("AppConfiguration")
struct AppConfigurationTests {
    final class MemoryTokenStore: TokenStore {
        var token: String?
        func read() throws -> String? { token }
        func write(_ token: String?) throws { self.token = token }
    }

    @Test func readsBuildSettingsFromInfoPlist() {
        let config = AppConfiguration(infoDictionary: [
            "WIOBaseURL": "http://192.168.0.10:8080", "WIODebugAPIToken": "",
        ])
        #expect(config.baseURL == URL(string: "http://192.168.0.10:8080"))
        #expect(config.debugAPIToken == nil)
    }

    /// xcconfig 값이 비었거나(Secrets.xcconfig 없음) `//` 주석으로 잘렸으면(`http:`) 주소가 없는 것으로 본다.
    @Test func missingOrTruncatedBaseURLIsNil() {
        #expect(AppConfiguration(infoDictionary: [:]).baseURL == nil)
        #expect(AppConfiguration(infoDictionary: ["WIOBaseURL": ""]).baseURL == nil)
        #expect(AppConfiguration(infoDictionary: ["WIOBaseURL": "http:"]).baseURL == nil)
    }

    @Test func debugTokenMovesToTheStoreOnlyOnce() throws {
        let store = MemoryTokenStore()
        let config = AppConfiguration(baseURL: nil, debugAPIToken: "from-xcconfig")
        try config.migrateDebugToken(into: store)
        #expect(store.token == "from-xcconfig")

        store.token = "typed-in-settings"
        try config.migrateDebugToken(into: store)
        #expect(store.token == "typed-in-settings")
    }
}

@Suite("NotificationService")
struct NotificationTriggerTests {
    /// 출발 5분 창 안에 들어온 추천은 "지금" 울린다. 달력 트리거로 넣으면 이미 지난 시각이라 영영 울리지 않는다.
    @Test func dueAlertsFireImmediatelyAndFutureOnesKeepTheirTime() throws {
        let now = Date()
        #expect(NotificationService.trigger(for: now, now: now) == nil)
        #expect(NotificationService.trigger(for: now.addingTimeInterval(-3), now: now) == nil)

        let fireAt = now.addingTimeInterval(3600)
        let trigger = try #require(
            NotificationService.trigger(for: fireAt, now: now) as? UNCalendarNotificationTrigger)
        let next = try #require(trigger.nextTriggerDate())
        #expect(abs(next.timeIntervalSince(fireAt)) < 1)
    }
}

/// 리다이렉트를 따라가 로그인 화면의 `200`을 받으면 기록을 보낸 것으로 착각한다.
@Suite("NoRedirects")
struct NoRedirectsTests {
    /// 모든 요청을 로그인 화면으로 돌린다. 따라온 요청에는 200을 준다.
    final class LoginProxy: URLProtocol {
        override class func canInit(with request: URLRequest) -> Bool { true }
        override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
        override func stopLoading() {}
        override func startLoading() {
            let url = request.url!
            let login = URL(string: "https://login.test/")!
            guard url.host != login.host else {
                let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)!
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
                client?.urlProtocol(self, didLoad: Data("<html>".utf8))
                client?.urlProtocolDidFinishLoading(self)
                return
            }
            let response = HTTPURLResponse(
                url: url, statusCode: 302, httpVersion: nil, headerFields: ["Location": login.absoluteString])!
            client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: login), redirectResponse: response)
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocolDidFinishLoading(self)
        }
    }

    @Test func theRedirectItselfIsTheResponse() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [LoginProxy.self]
        let session = URLSession(configuration: configuration, delegate: NoRedirects(), delegateQueue: nil)
        let client = APIClient(
            configuration: APIConfiguration(baseURL: URL(string: "https://wio.test")!, apiToken: "t"),
            transport: URLSessionTransport(session: session))
        await #expect(throws: APIError.http(status: 302, problem: nil, body: "")) {
            try await client.deleteTrip(id: 1)
        }
    }
}
