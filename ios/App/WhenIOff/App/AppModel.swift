import CoreLocation
import Foundation
import SwiftUI
import UserNotifications
import WhenIOffKit
import WhenIOffRecorder

/// 앱 전체의 연결 지점. 시스템 어댑터를 ``RecordingSession``에 잇고, 화면에 상태를 내보낸다.
///
/// 앱은 대부분 꺼져 있다가 지역 사건·알림 액션·BGAppRefreshTask로 잠깐 깨어난다. 그래서 ``launch()``는
/// `didFinishLaunching` 안에서(화면이 없어도) 불리고, 깨어날 때마다 할 일(tick, outbox)을 한다.
@MainActor
final class AppModel: ObservableObject {
    static let shared = AppModel()

    let configuration = AppConfiguration(infoDictionary: Bundle.main.infoDictionary ?? [:])
    let location = LocationService()
    let notifications = NotificationService()
    private let tokenStore: any TokenStore = KeychainTokenStore()
    private let network = NetworkMonitor()
    private let transport: any HTTPTransport = {
        let configuration = URLSessionConfiguration.default
        // 지역 사건으로 깨어난 몇 초 안에 끝나야 한다. 못 받으면 outbox가 다시 보낸다.
        configuration.timeoutIntervalForRequest = 15
        configuration.waitsForConnectivity = false
        return URLSessionTransport(
            session: URLSession(configuration: configuration, delegate: NoRedirects(), delegateQueue: nil))
    }()

    private(set) var session: RecordingSession?
    @Published private(set) var startupError: String?
    @Published private(set) var locationStatus: CLAuthorizationStatus = .notDetermined
    /// 아직 읽지 않았으면 `nil` (비동기로만 읽을 수 있다).
    @Published private(set) var notificationStatus: UNAuthorizationStatus?
    @Published private(set) var hasToken = false
    @Published private(set) var routeError: String?
    @Published private(set) var refreshing = false
    /// 형식이 맞지 않아 옆으로 옮긴 저장 파일 (기록 확인 화면에 알린다).
    @Published private(set) var unreadableFiles: [String] = []
    /// 세션 상태가 바뀔 때마다 오른다 (화면 갱신용).
    @Published private(set) var revision = 0

    private let background = UIKitBackgroundActivity()
    private var launched = false
    private var ticker: Task<Void, Never>?
    /// 출발 알림을 위해 추천을 다시 조회할 시각.
    private var nextAlertRefresh: Date?

    var client: APIClient? {
        configuration.client(token: try? tokenStore.read(), transport: transport)
    }

    // MARK: 생명주기

    func launch() {
        guard !launched else { return }
        launched = true
        notifications.activate()
        BackgroundRefresh.register { [weak self] in await self?.backgroundRefresh() }
        locationStatus = location.authorizationStatus
        location.onAuthorizationChange = { [weak self] in
            guard let self else { return }
            let before = locationStatus
            locationStatus = location.authorizationStatus
            // 허용 전에 건 지역은 OS가 거부했다. 앱이 뜰 때마다 오는 첫 알림(값이 그대로)에서는 다시 세우지 않는다 —
            // 방금 앱을 깨운 지역 사건은 걸어 둔 그 계획으로 풀어야 한다.
            if locationStatus != before, locationStatus == .authorizedAlways { session?.replan() }
        }
        network.onRestored = { [weak self] in self?.session?.outbox.expedite() }
        network.start()
        location.onEvents = { [weak self] events in self?.deliver(events) }
        notifications.onEvents = { [weak self] events in self?.deliver(events) }
        openSession()
        // 앱을 화면에서 내려도 멈추지 않는다: 기록 중에는 위치 갱신 덕분에 백그라운드에서도 계속 돌아, 집으로 돌아왔거나
        // 도착을 놓친 기록을 접고 GPS를 끈다. 기록 중이 아니면 앱과 함께 멈춘다.
        ticker = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 30 * 1_000_000_000)
                self?.session?.handle(.tick(Date()))
            }
        }
    }

    /// 기록을 열지 못한 채(첫 잠금 해제 전에 깨어났다) 살아남은 프로세스에도 사건은 온다. 그때 다시 열어 본다 — 앱을 열
    /// 때까지 미루면 그날 집을 나선 것이 통째로 빠진다.
    private func deliver(_ events: [RecorderEvent]) {
        openSession()
        session?.handle(events)
    }

    /// 저장된 기록을 연다. 재부팅 뒤 첫 잠금 해제 전에 깨어났으면 실패하고, 다음 사건·백그라운드 조회·앱을 열 때 다시
    /// 시도한다.
    private func openSession() {
        guard session == nil else { return }
        #if DEBUG
            try? configuration.migrateDebugToken(into: tokenStore)
        #endif
        hasToken = (try? tokenStore.read()) != nil

        do {
            let directory = try AppPaths.dataDirectory()
            unreadableFiles = AppPaths.unreadableFiles(in: directory)
            let session = try RecordingSession(directory: directory, location: location, notifier: notifications)
            session.onChange = { [weak self] in self?.revision += 1 }
            session.onTripEnded = { [weak self] in Task { await self?.refresh() } }
            session.outbox.background = background
            session.outbox.client = client
            self.session = session
            startupError = nil
        } catch {
            // 재부팅 후 첫 잠금 해제 전에는 보호된 파일을 읽을 수 없다. 빈 상태로 시작해 덮어쓰지 않는다.
            startupError = "기록 파일을 열지 못했어요. 기기 잠금을 해제한 뒤 앱을 다시 열어 주세요.\n\(error)"
            return
        }
        // 깨어날 때마다: 시간 초과·GPS 묶음 정리, 밀린 전송, 기록 중이었으면 GPS 다시 켜기.
        session?.handle(.tick(Date()))
        session?.resume()
    }

    func becameActive() async {
        openSession()
        locationStatus = location.authorizationStatus
        notificationStatus = await notifications.authorizationStatus()
        session?.handle(.tick(Date()))
        session?.outbox.expedite()
        await refresh()
    }

    private func backgroundRefresh() async {
        openSession()
        session?.handle(.tick(Date()))
        await refresh()
        await session?.outbox.flush()
        // 방금 보내기에 실패했으면 그 재시도 시각이 새로 생겼다.
        scheduleRefresh()
    }

    /// 경로를 다시 받아 geofence를 맞추고, 출발 알림을 갱신한 뒤 다음 백그라운드 조회를 예약한다.
    func refresh() async {
        guard let session, let client else { return scheduleRefresh() }
        let token = background.begin("refresh")
        refreshing = true
        defer {
            refreshing = false
            background.end(token)
        }
        do {
            let fetched = try await fetchActiveRoutes(client)
            session.updateRoutes(fetched.routes, names: fetched.names)
            session.outbox.resumeIfPaused()
            routeError = nil
        } catch {
            // 오프라인이면 마지막으로 받은 경로로 계속 기록한다.
            routeError = (error as? APIError)?.message ?? String(describing: error)
        }
        nextAlertRefresh = await session.refreshDepartureAlerts(client: client, scheduler: notifications)
        scheduleRefresh()
    }

    /// 기록을 아직 못 열었으면 다음 시각을 모른다. 걸어 둔 조회를 지우지 않는다.
    private func scheduleRefresh() {
        guard let session else { return }
        BackgroundRefresh.schedule(at: [nextAlertRefresh, session.outbox.nextWakeAt].compactMap { $0 }.min())
    }

    // MARK: 권한

    func requestLocation() {
        location.requestAuthorization()
    }

    func requestNotifications() async {
        _ = await notifications.requestAuthorization()
        notificationStatus = await notifications.authorizationStatus()
    }

    // MARK: 설정

    func saveToken(_ token: String) async {
        do {
            try tokenStore.write(token.trimmingCharacters(in: .whitespacesAndNewlines))
        } catch {
            routeError = "토큰을 저장하지 못했어요: \(error)"
            return
        }
        hasToken = (try? tokenStore.read()) != nil
        session?.outbox.client = client
        session?.outbox.resume()
        await refresh()
    }
}
