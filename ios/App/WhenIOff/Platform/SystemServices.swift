import BackgroundTasks
import Foundation
import Network
import UIKit

/// `NWPathMonitor`: 네트워크가 돌아오면 outbox 재시도 대기를 풀어 바로 보낸다 (ADR 0003 §5).
@MainActor
final class NetworkMonitor {
    private let monitor = NWPathMonitor()
    private var wasSatisfied = true
    var onRestored: (() -> Void)?

    func start() {
        monitor.pathUpdateHandler = { [weak self] path in
            let satisfied = path.status == .satisfied
            Task { @MainActor in self?.update(satisfied: satisfied) }
        }
        monitor.start(queue: DispatchQueue(label: "wio.network"))
    }

    private func update(satisfied: Bool) {
        defer { wasSatisfied = satisfied }
        if satisfied, !wasSatisfied { onRestored?() }
    }
}

/// 백그라운드에서 깨어나 outbox를 보내는 동안 OS에 시간을 더 달라고 한다.
@MainActor
final class UIKitBackgroundActivity: BackgroundActivity {
    private var tasks: [Int: UIBackgroundTaskIdentifier] = [:]
    private var nextToken = 0

    func begin(_ name: String) -> Int {
        nextToken += 1
        let token = nextToken
        tasks[token] = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
            MainActor.assumeIsolated { self?.end(token) }
        }
        return token
    }

    /// 시간이 다 돼 OS가 먼저 끝냈으면 아무것도 하지 않는다 (같은 식별자를 두 번 끝내지 않는다).
    func end(_ token: Int) {
        guard let identifier = tasks.removeValue(forKey: token) else { return }
        UIApplication.shared.endBackgroundTask(identifier)
    }
}

/// 리다이렉트를 따라가지 않는다. API는 리다이렉트하지 않으므로 앞단(로그인 프록시, 주소 이전)이 끼어든 것인데, 따라가면
/// POST가 GET으로 바뀌어 로그인 화면이 `200`으로 오고 outbox가 기록을 보낸 것으로 착각한다. 3xx를 그대로 받으면 재시도한다.
final class NoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
}

/// BGAppRefreshTask (ADR 0003 §5, §8): 경로·추천 재조회, 출발 알림 갱신, outbox 깨우기.
enum BackgroundRefresh {
    /// Info.plist `BGTaskSchedulerPermittedIdentifiers`와 같아야 한다.
    static let identifier = "com.kangsiwoo.whenioff.refresh"

    /// `didFinishLaunching`이 끝나기 전에 불러야 한다.
    static func register(_ work: @escaping @MainActor () async -> Void) {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: nil) { task in
            // 도중에 앱이 죽어도 다음 조회가 이어지게 먼저 걸어 둔다. 끝나면 `work`가 제 시각으로 바꾼다.
            schedule(at: Date().addingTimeInterval(60 * 60))
            let job = Task { @MainActor in
                await work()
                task.setTaskCompleted(success: true)
            }
            task.expirationHandler = { job.cancel() }
        }
    }

    /// `date`가 없으면 예약하지 않는다 (다음 조회는 앱을 열거나 이동이 끝났을 때).
    static func schedule(at date: Date?) {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: identifier)
        guard let date else { return }
        let request = BGAppRefreshTaskRequest(identifier: identifier)
        request.earliestBeginDate = date
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            // 시뮬레이터는 BGTaskScheduler를 지원하지 않아 여기로 온다.
            NSLog("[wio] background refresh not scheduled: %@", String(describing: error))
        }
    }
}
