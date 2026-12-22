import Foundation
import WhenIOffKit

/// 알림 계산에 필요한 추천 값 (`GET /commute-routes/{id}/recommendation/latest`).
public struct DepartureAdvice: Sendable, Equatable {
    public var routeId: Int64
    public var recommendedLeaveHomeAt: Date
    public var targetArrivalAt: Date
    public var catchProbability: Double
    public var modelVersion: String
    /// 서버가 준 표본 수 (``DepartureRecommendation/minTransitSampleCount``). 없으면 `nil`.
    public var minTransitSampleCount: Int?

    public init(
        routeId: Int64,
        recommendedLeaveHomeAt: Date,
        targetArrivalAt: Date,
        catchProbability: Double,
        modelVersion: String,
        minTransitSampleCount: Int? = nil
    ) {
        self.routeId = routeId
        self.recommendedLeaveHomeAt = recommendedLeaveHomeAt
        self.targetArrivalAt = targetArrivalAt
        self.catchProbability = catchProbability
        self.modelVersion = modelVersion
        self.minTransitSampleCount = minTransitSampleCount
    }

    public init(routeId: Int64, _ recommendation: DepartureRecommendation) {
        self.init(
            routeId: routeId,
            recommendedLeaveHomeAt: recommendation.recommendedLeaveHomeAt,
            targetArrivalAt: recommendation.targetArrivalAt,
            catchProbability: recommendation.catchProbability,
            modelVersion: recommendation.modelVersion,
            minTransitSampleCount: recommendation.minTransitSampleCount
        )
    }
}

/// 콜드스타트 판정 (#8: 구간별 샘플 5 미만이면 "아직 데이터가 적어 보수적으로 추천").
///
/// `model_version`이 v1(콜드스타트 기본값만 쓰는 모델)이면 무조건 콜드스타트다. 그 밖에는
/// 1. 추천 응답에 표본 수(`minTransitSampleCount`, #86)가 있으면 그것을 쓴다 — 모델이 고른 차량의 입력이 실제로 기댄
///    표본 수라 이력에서 센 값보다 정확하다(보정 배치 전, 밴드별 상속, 기본값으로 내려간 입력을 반영한다)
/// 2. 없으면(표본 수를 기록하기 전의 추천, TRANSIT 구간이 없는 경로) 앱이 가진 이력(`GET /commute-trips?routeId=`)에서
///    구간별로 **출발 시각이 기록된 시도 수**를 센다
///
/// 기준 5는 analytics `MIN_CALIBRATION_SAMPLES`와 같다.
public enum ColdStart {
    public static let minSamplesPerLeg = 5

    /// 서버 표본 수를 먼저, 없으면 이력 휴리스틱(``isColdStart(modelVersion:transitLegIds:samplesByLeg:)``).
    public static func isColdStart(
        _ advice: DepartureAdvice,
        transitLegIds: [Int64],
        samplesByLeg: @autoclosure () -> [Int64: Int]
    ) -> Bool {
        if advice.modelVersion == "v1" { return true }
        if let count = advice.minTransitSampleCount { return count < minSamplesPerLeg }
        return isColdStart(
            modelVersion: advice.modelVersion, transitLegIds: transitLegIds, samplesByLeg: samplesByLeg())
    }

    public static func samplesByLeg(_ trips: [CommuteTrip]) -> [Int64: Int] {
        var counts: [Int64: Int] = [:]
        for attempt in trips.flatMap(\.boardingAttempts) where attempt.vehicleActualDepartureAt != nil {
            counts[attempt.routeLegId, default: 0] += 1
        }
        return counts
    }

    public static func isColdStart(modelVersion: String, transitLegIds: [Int64], samplesByLeg: [Int64: Int]) -> Bool {
        if modelVersion == "v1" { return true }
        return transitLegIds.contains { (samplesByLeg[$0] ?? 0) < minSamplesPerLeg }
    }
}

/// 예약할 로컬 알림 (UserNotifications에 그대로 옮긴다).
public struct LocalAlert: Codable, Sendable, Equatable {
    public var identifier: String
    public var fireAt: Date
    public var title: String
    public var body: String

    public init(identifier: String, fireAt: Date, title: String, body: String) {
        self.identifier = identifier
        self.fireAt = fireAt
        self.title = title
        self.body = body
    }
}

/// 할 일. 둘 다 비면 그대로 둔다.
public struct DepartureAlertPlan: Sendable, Equatable {
    public var cancel: [String]
    public var schedule: LocalAlert?

    public init(cancel: [String] = [], schedule: LocalAlert? = nil) {
        self.cancel = cancel
        self.schedule = schedule
    }

    public var isEmpty: Bool { cancel.isEmpty && schedule == nil }
}

/// 출발 알림 예약 계산 (ADR 0003 §8, #8).
///
/// `recommended_leave_home_at − 5분`에 "지금 나가세요 (성공 확률 P%)". 추천이 갱신될 때마다 다시 계산해
/// 바뀐 경우에만 다시 예약한다. 알림 식별자는 (경로, 목표 날짜 KST)라 보통 하루에 한 번만 울린다.
///
/// 예외는 울린 뒤에 출발이 크게 늦춰졌을 때다. 시간표가 없는 버스는 지금 보이는 차만 후보라, 뒤차가 보이기 전의 추천은
/// 40~60분 이를 수 있다. 그 알림이 그날의 유일한 알림이 되지 않게, 아직 나서지 않았으면 바뀐 시각에 다시 울린다.
public struct DepartureAlertPlanner: Sendable {
    /// 출발 시각보다 이만큼 먼저 알린다.
    public var leadTime: TimeInterval
    /// 예약된 알림과 이 이내로 차이 나면 다시 예약하지 않는다 (추천 재계산의 작은 흔들림).
    public var rescheduleThreshold: TimeInterval
    /// 목표 도착 이만큼 전부터 추천을 다시 조회한다.
    public var refreshWindow: TimeInterval
    /// 조회 창 안에서, 그리고 조회에 실패했을 때의 조회 간격 (BGAppRefreshTask는 이보다 늦게 깨울 수 있다).
    public var refreshInterval: TimeInterval
    /// 추천이 한 번도 없던 경로의 조회 간격. 언제 생길지 모르지만 배터리를 아끼려고 드물게 본다.
    public var idleRefreshInterval: TimeInterval
    /// 마지막으로 울린 알림이 말한 출발 시각보다 이만큼 이상 늦춰졌을 때만 다시 울린다.
    public var realertShift: TimeInterval
    /// 한 경로가 하루에 울리는 횟수: 처음 하나와 정정 둘. 추천은 10분마다 바뀔 수 있어 막지 않으면 아침 내내 울리고, 그러면
    /// 정작 나가야 할 때의 알림도 무시하게 된다. 상한에 걸려 놓치는 것은 더 늦춰진 시각뿐이라 지각하지는 않는다.
    public var maxAlertsPerDay: Int

    public init(
        leadTime: TimeInterval = 5 * 60,
        rescheduleThreshold: TimeInterval = 30,
        refreshWindow: TimeInterval = 120 * 60,
        refreshInterval: TimeInterval = 15 * 60,
        idleRefreshInterval: TimeInterval = 60 * 60,
        realertShift: TimeInterval = 10 * 60,
        maxAlertsPerDay: Int = 3
    ) {
        self.leadTime = leadTime
        self.rescheduleThreshold = rescheduleThreshold
        self.refreshWindow = refreshWindow
        self.refreshInterval = refreshInterval
        self.idleRefreshInterval = idleRefreshInterval
        self.realertShift = realertShift
        self.maxAlertsPerDay = maxAlertsPerDay
    }

    /// `number`는 그날 몇 번째 알림인지. 첫 알림은 번호를 붙이지 않는다 — 앞 버전이 예약했거나 울린 것과 같은 식별자다.
    public static func identifier(routeId: Int64, targetArrivalAt: Date, number: Int = 1) -> String {
        let first = "\(identifierPrefix(routeId: routeId))\(LocalDate(targetArrivalAt))"
        return number == 1 ? first : "\(first).\(number)"
    }

    /// 한 경로의 출발 알림 식별자 접두사. 경로마다 하나만 예약돼 있다.
    public static func identifierPrefix(routeId: Int64) -> String { "wio.departure.\(routeId)." }

    /// 활성 경로의 것이 아닌 예약 — 경로를 끄거나 지웠는데 남은 알림이다.
    public static func orphans(_ identifiers: [String], routes: [RecorderRoute]) -> [String] {
        identifiers.filter { identifier in
            !routes.contains { identifier.hasPrefix(identifierPrefix(routeId: $0.id)) }
        }
    }

    /// `route`로 지금 나섰다: 같은 날 이 경로와 대안 경로에 예약돼 있던 알림. 이미 걷고 있는데 "지금 나가세요"가 울리지
    /// 않게 지운다. `scheduled`는 식별자 → 울릴 시각.
    public static func alertsToCancel(
        leaving route: RecorderRoute, at now: Date, routes: [RecorderRoute], scheduled: [String: Date]
    ) -> [String] {
        let prefixes = alternatives(of: route.id, in: routes + [route]).map(identifierPrefix)
        return scheduled.filter { identifier, fireAt in
            fireAt > now && LocalDate(fireAt) == LocalDate(now) && prefixes.contains { identifier.hasPrefix($0) }
        }.keys.sorted()
    }

    /// 같은 곳에서 같은 방향으로 가는 경로들의 id (자신 포함).
    static func alternatives(of routeId: Int64, in routes: [RecorderRoute]) -> Set<Int64> {
        guard let route = routes.first(where: { $0.id == routeId }) else { return [routeId] }
        return Set(routes.filter { $0.isAlternative(to: route) }.map(\.id))
    }

    /// 대안 경로가 있으면 알림마다 어느 경로인지 써야 한다 (같은 아침에 둘이 다른 시각에 울린다).
    public static func needsRouteName(_ routeId: Int64, in routes: [RecorderRoute]) -> Bool {
        alternatives(of: routeId, in: routes).count > 1
    }

    /// - Parameters:
    ///   - advice: 최신 추천. 없으면(404) 예약된 알림을 지운다
    ///   - pending: 이 경로로 지금 예약돼 있는 알림
    ///   - delivered: 이미 울린 알림 식별자 — 출발이 ``realertShift`` 이상 늦춰지지 않으면 같은 날 다시 울리지 않는다
    ///   - toldLeaveAt: 식별자 → 그 알림이 말한 출발 시각. 울린 알림의 것을 모르면 늦춰졌는지도 몰라 다시 울리지 않는다
    ///   - alreadyLeft: 오늘 이 경로의 trip이 이미 시작됐다 (이미 나섰으면 알릴 필요가 없다)
    ///   - isColdStart: ``ColdStart/isColdStart(_:transitLegIds:samplesByLeg:)``
    ///   - routeName: 본문에 쓸 경로 이름. 헷갈릴 때만 준다 (``needsRouteName(_:in:)``)
    public func plan(
        advice: DepartureAdvice?,
        pending: LocalAlert?,
        delivered: Set<String>,
        toldLeaveAt: [String: Date] = [:],
        alreadyLeft: Bool,
        isColdStart: Bool,
        routeName: String? = nil,
        now: Date
    ) -> DepartureAlertPlan {
        let desired = advice.flatMap {
            desiredAlert(
                $0, delivered: delivered, toldLeaveAt: toldLeaveAt, alreadyLeft: alreadyLeft, isColdStart: isColdStart,
                routeName: routeName, now: now)
        }
        guard let desired else {
            return DepartureAlertPlan(cancel: pending.map { [$0.identifier] } ?? [])
        }
        if let pending, pending.identifier == desired.identifier, pending.title == desired.title,
            pending.body == desired.body, abs(pending.fireAt.timeIntervalSince(desired.fireAt)) < rescheduleThreshold
        {
            return DepartureAlertPlan()
        }
        let stale = pending.flatMap { $0.identifier == desired.identifier ? nil : $0.identifier }
        return DepartureAlertPlan(cancel: stale.map { [$0] } ?? [], schedule: desired)
    }

    private func desiredAlert(
        _ advice: DepartureAdvice,
        delivered: Set<String>,
        toldLeaveAt: [String: Date],
        alreadyLeft: Bool,
        isColdStart: Bool,
        routeName: String?,
        now: Date
    ) -> LocalAlert? {
        // 출발 시각이 지났으면 늦었다 — 알림은 도움이 안 된다. 5분 창 안에 들어온 추천은 바로 알린다.
        guard !alreadyLeft, now < advice.recommendedLeaveHomeAt else { return nil }
        func identifier(_ number: Int) -> String {
            Self.identifier(routeId: advice.routeId, targetArrivalAt: advice.targetArrivalAt, number: number)
        }
        let rung = (1...maxAlertsPerDay).last { delivered.contains(identifier($0)) } ?? 0
        guard rung < maxAlertsPerDay else { return nil }
        var movedFrom: Date?
        if rung > 0 {
            guard let told = toldLeaveAt[identifier(rung)],
                advice.recommendedLeaveHomeAt.timeIntervalSince(told) >= realertShift
            else { return nil }
            movedFrom = told
        }
        let fireAt = max(advice.recommendedLeaveHomeAt.addingTimeInterval(-leadTime), now)
        return LocalAlert(
            identifier: identifier(rung + 1),
            fireAt: fireAt,
            title: "지금 나가세요 (성공 확률 \(Self.percent(advice.catchProbability))%)",
            body: (routeName.map { "\($0) · " } ?? "")
                + Self.body(advice, movedFrom: movedFrom, isColdStart: isColdStart)
        )
    }

    /// 버림으로 표시한다 — 0.999를 "100%"로 올려 확실하다고 말하지 않는다.
    static func percent(_ probability: Double) -> Int {
        Int((min(max(probability, 0), 1) * 100).rounded(.down))
    }

    /// `movedFrom`은 앞서 울린 알림이 말한 출발 시각. 왜 또 울리는지 알 수 있게 바뀐 것을 먼저 쓴다.
    static func body(_ advice: DepartureAdvice, movedFrom: Date?, isColdStart: Bool) -> String {
        let leave = kstClock(advice.recommendedLeaveHomeAt)
        let departure = movedFrom.map { "출발 시각이 늦춰졌어요: \(kstClock($0)) → \(leave)" } ?? "\(leave) 출발 권장"
        let main = "\(departure) · \(kstClock(advice.targetArrivalAt)) 도착 목표"
        return isColdStart ? main + "\n아직 데이터가 적어 보수적으로 추천했어요" : main
    }

    static func kstClock(_ date: Date) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .seoul
        let c = calendar.dateComponents([.hour, .minute], from: date)
        func pad(_ value: Int?) -> String { (value ?? 0) < 10 ? "0\(value ?? 0)" : "\(value ?? 0)" }
        return "\(pad(c.hour)):\(pad(c.minute))"
    }

    /// 추천이 가리키는 날(출발 권장 시각의 KST 날짜)에 이 경로나 대안 경로로 이미 나섰나 —
    /// ``plan(advice:pending:delivered:toldLeaveAt:alreadyLeft:isColdStart:routeName:now:)``의 `alreadyLeft`. 서버 이력에 그날 이동한
    /// trip이 있거나, 아직 올라가지 않은 로컬 기록이 그날 시작했거나 끝났다 (지하에서 나서 outbox에만 있는 trip도 센다).
    ///
    /// 서버 trip은 정류장이나 도착지에 닿은 것만 센다. 시각이 `leftHomeAt`뿐인 trip은 잠깐 나갔다 돌아와 접은 기록이다
    /// (점심에 회사를 나섰다 들어오면 하나 생긴다) — 그것으로 저녁 알림을 끄지 않는다.
    public static func alreadyLeft(
        for advice: DepartureAdvice, routes: [RecorderRoute], serverTrips: [CommuteTrip], recorder: RecorderState
    ) -> Bool {
        let day = LocalDate(advice.recommendedLeaveHomeAt)
        let routeIds = alternatives(of: advice.routeId, in: routes)
        let moved = serverTrips.contains {
            routeIds.contains($0.routeId) && $0.tripDate == day
                && ($0.arrivedDestinationAt != nil || !$0.boardingAttempts.isEmpty)
        }
        if moved { return true }
        if let trip = recorder.trip, routeIds.contains(trip.route.id), LocalDate(trip.key.leftHomeAt) == day {
            return true
        }
        return routeIds.contains { id in recorder.lastTripEndedAt[id].map { LocalDate($0) == day } ?? false }
    }

    /// 다음에 추천을 다시 조회할 시각 (BGAppRefreshTask의 `earliestBeginDate`). 목표 120분 전부터 목표까지 15분마다.
    ///
    /// 출발 시각이 지나도 아직 나서지 않았으면 계속 본다 — 이르게 나온 추천은 그 시각이 지난 뒤에야 뒤로 밀리기도 한다.
    /// 나섰거나 목표 시각이 지났으면 **다음 날 같은 시간대**로 넘긴다. 서버는 그날 추천을 목표 120분 전에야 계산하고(그 전의
    /// `latest`는 지난 추천이다), 여기서 예약을 끊으면 앱을 열지 않은 다음 날 아침에는 알림이 오지 않는다. 다음 날 창에
    /// 들어왔는데 아직 지난 추천이면 새 추천이 나올 때까지 창 안의 간격으로 다시 본다.
    ///
    /// `alreadyLeft`는 ``alreadyLeft(for:routes:serverTrips:recorder:)``. 추천이 가리키는 날에만 걸린다.
    public func nextRefreshAt(advice: DepartureAdvice?, alreadyLeft: Bool = false, now: Date) -> Date {
        guard let advice else { return now.addingTimeInterval(idleRefreshInterval) }
        let day: TimeInterval = 24 * 60 * 60  // 한국은 서머타임이 없다
        let elapsed = now.timeIntervalSince(advice.targetArrivalAt)
        var shift = elapsed < 0 ? 0 : ((elapsed / day).rounded(.down) + 1) * day
        if alreadyLeft { shift = max(shift, day) }
        let target = advice.targetArrivalAt.addingTimeInterval(shift)
        let windowStart = target.addingTimeInterval(-refreshWindow)
        if now < windowStart { return windowStart }
        return min(now.addingTimeInterval(refreshInterval), target)
    }
}
