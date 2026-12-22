import Foundation
import Testing
import WhenIOffKit

@testable import WhenIOffRecorder

@Suite("DepartureAlertPlanner")
struct DepartureAlertPlannerTests {
    let planner = DepartureAlertPlanner()
    let id = "wio.departure.1.2026-09-28"

    func advice(leave: Date = kst(8, 0), target: Date = kst(9, 0), probability: Double = 0.91) -> DepartureAdvice {
        DepartureAdvice(
            routeId: 1, recommendedLeaveHomeAt: leave, targetArrivalAt: target, catchProbability: probability,
            modelVersion: "v2")
    }

    func plan(
        _ advice: DepartureAdvice?,
        pending: LocalAlert? = nil,
        delivered: Set<String> = [],
        toldLeaveAt: [String: Date] = [:],
        alreadyLeft: Bool = false,
        coldStart: Bool = false,
        now: Date
    ) -> DepartureAlertPlan {
        planner.plan(
            advice: advice, pending: pending, delivered: delivered, toldLeaveAt: toldLeaveAt, alreadyLeft: alreadyLeft,
            isColdStart: coldStart, now: now)
    }

    @Test func schedulesFiveMinutesBeforeTheRecommendedDeparture() throws {
        let result = plan(advice(), now: kst(6, 0))
        let alert = try #require(result.schedule)
        #expect(result.cancel.isEmpty)
        #expect(alert.identifier == id)
        #expect(alert.fireAt == kst(7, 55))
        #expect(alert.title == "지금 나가세요 (성공 확률 91%)")
        #expect(alert.body == "08:00 출발 권장 · 09:00 도착 목표")
    }

    @Test func coldStartSaysTheRecommendationIsConservative() throws {
        let alert = try #require(plan(advice(), coldStart: true, now: kst(6, 0)).schedule)
        #expect(alert.body == "08:00 출발 권장 · 09:00 도착 목표\n아직 데이터가 적어 보수적으로 추천했어요")
    }

    /// 추천이 갱신되면 같은 식별자로 다시 예약한다 (UserNotifications가 교체). 작은 흔들림은 무시.
    @Test func reschedulesOnlyWhenTheRecommendationMoves() throws {
        let first = try #require(plan(advice(), now: kst(6, 0)).schedule)

        #expect(plan(advice(), pending: first, now: kst(6, 15)).isEmpty)
        #expect(plan(advice(leave: kst(8, 0, 20)), pending: first, now: kst(6, 15)).isEmpty)

        let moved = plan(advice(leave: kst(7, 52)), pending: first, now: kst(6, 30))
        #expect(moved.cancel.isEmpty)
        #expect(moved.schedule?.identifier == id)
        #expect(moved.schedule?.fireAt == kst(7, 47))

        let probability = plan(advice(probability: 0.85), pending: first, now: kst(6, 30))
        #expect(probability.schedule?.title == "지금 나가세요 (성공 확률 85%)")
    }

    @Test func insideTheLeadWindowAlertsNowAndAfterDepartureNotAtAll() {
        #expect(plan(advice(), now: kst(7, 57)).schedule?.fireAt == kst(7, 57))
        #expect(plan(advice(), now: kst(8, 0)).isEmpty)

        let pending = LocalAlert(identifier: id, fireAt: kst(7, 55), title: "t", body: "b")
        #expect(plan(advice(), pending: pending, now: kst(8, 1)) == DepartureAlertPlan(cancel: [id]))
    }

    @Test func noRecommendationCancels() {
        let pending = LocalAlert(identifier: id, fireAt: kst(7, 55), title: "t", body: "b")
        #expect(plan(nil, pending: pending, now: kst(6, 0)) == DepartureAlertPlan(cancel: [id]))
        #expect(plan(nil, now: kst(6, 0)).isEmpty)
    }

    @Test func alreadyLeftOrAlreadyAlertedDoesNotAlertAgain() {
        let pending = LocalAlert(identifier: id, fireAt: kst(7, 55), title: "t", body: "b")
        #expect(
            plan(advice(), pending: pending, alreadyLeft: true, now: kst(7, 40)) == DepartureAlertPlan(cancel: [id]))
        #expect(plan(advice(), delivered: [id], now: kst(7, 56)).isEmpty)
    }

    /// 08:00에 나가라고 이미 울렸는데(시간표 없는 버스는 보이는 차만 후보라 이르게 나온다) 뒤차가 보여 08:40으로 밀렸다.
    /// 바뀐 시각에 한 번 더 울리고, 늦춰졌다고 말한다.
    @Test func ringsAgainWhenTheDepartureMovesLaterAfterTheAlertRang() throws {
        let told = [id: kst(8, 0)]
        let result = plan(advice(leave: kst(8, 40)), delivered: [id], toldLeaveAt: told, now: kst(8, 5))
        let alert = try #require(result.schedule)
        #expect(result.cancel.isEmpty)
        #expect(alert.identifier == "\(id).2")
        #expect(alert.fireAt == kst(8, 35))
        #expect(alert.title == "지금 나가세요 (성공 확률 91%)")
        #expect(alert.body == "출발 시각이 늦춰졌어요: 08:00 → 08:40 · 09:00 도착 목표")

        // 울리기 전에 또 밀리면 마지막 시각에만 울린다.
        let again = plan(
            advice(leave: kst(8, 50)), pending: alert, delivered: [id], toldLeaveAt: told, now: kst(8, 20))
        #expect(again.cancel.isEmpty)
        #expect(again.schedule?.identifier == "\(id).2")
        #expect(again.schedule?.fireAt == kst(8, 45))
        // 알린 시각 근처로 되돌아오면 정정할 것이 없다.
        #expect(
            plan(advice(leave: kst(8, 9)), pending: alert, delivered: [id], toldLeaveAt: told, now: kst(8, 5))
                == DepartureAlertPlan(cancel: ["\(id).2"]))
    }

    /// 첫 알림이 울리기 전에 밀린 것을 알았으면 바뀐 시각에만, 보통 문구로 울린다.
    @Test func shiftKnownBeforeTheFirstAlertRingsOnlyOnce() throws {
        let first = try #require(plan(advice(), now: kst(7, 0)).schedule)
        let moved = plan(advice(leave: kst(8, 40)), pending: first, now: kst(7, 30))
        #expect(moved.cancel.isEmpty)
        #expect(moved.schedule?.identifier == id)
        #expect(moved.schedule?.fireAt == kst(8, 35))
        #expect(moved.schedule?.body == "08:40 출발 권장 · 09:00 도착 목표")
    }

    @Test func doesNotRingAgainForSmallEarlierOrPastTimesOrAfterLeaving() {
        let told = [id: kst(8, 0)]
        func again(_ leave: Date, left: Bool = false, now: Date = kst(7, 56)) -> DepartureAlertPlan {
            plan(advice(leave: leave), delivered: [id], toldLeaveAt: told, alreadyLeft: left, now: now)
        }
        #expect(again(kst(8, 9, 59)).isEmpty)
        #expect(!again(kst(8, 10)).isEmpty)
        #expect(again(kst(7, 58)).isEmpty)
        #expect(again(kst(8, 40), now: kst(8, 40)).isEmpty)
        #expect(again(kst(8, 40), left: true).isEmpty)
        // 앞 버전에서 울린 알림은 무슨 시각을 말했는지 모른다. 다시 울리지 않는다.
        #expect(plan(advice(leave: kst(8, 40)), delivered: [id], now: kst(8, 5)).isEmpty)
    }

    /// 밀릴 때마다 마지막으로 알린 시각과 비교하고, 하루 세 번에서 멈춘다.
    @Test func ringsAtMostThreeTimesADay() {
        let ids = [id, "\(id).2", "\(id).3"]
        let told = [ids[0]: kst(7, 20), ids[1]: kst(7, 50), ids[2]: kst(8, 10)]
        #expect(
            plan(advice(), delivered: Set(ids[..<2]), toldLeaveAt: told, now: kst(7, 51)).schedule?.identifier == ids[2]
        )
        #expect(
            plan(advice(leave: kst(7, 55)), delivered: Set(ids[..<2]), toldLeaveAt: told, now: kst(7, 51)).isEmpty)
        #expect(plan(advice(leave: kst(8, 40)), delivered: Set(ids), toldLeaveAt: told, now: kst(8, 11)).isEmpty)
    }

    /// 다음날 추천이 오면 전날 알림(남아 있다면)을 지우고 새 날짜로 예약한다.
    @Test func nextDaysRecommendationReplacesTheOldAlert() {
        let old = LocalAlert(identifier: id, fireAt: kst(7, 55), title: "t", body: "b")
        let tomorrow = plan(advice(leave: kst(32, 0), target: kst(33, 0)), pending: old, now: kst(19, 0))
        #expect(tomorrow.cancel == [id])
        #expect(tomorrow.schedule?.identifier == "wio.departure.1.2026-09-29")
    }

    @Test func probabilityIsRoundedDown() {
        #expect(DepartureAlertPlanner.percent(0.999) == 99)
        #expect(DepartureAlertPlanner.percent(1) == 100)
        #expect(DepartureAlertPlanner.percent(-0.1) == 0)
    }

    /// 같은 아침에 두 경로가 울리면 어느 경로인지 알아야 한다.
    @Test func bodyNamesTheRouteWhenAsked() throws {
        let alert = try #require(
            planner.plan(
                advice: advice(), pending: nil, delivered: [], alreadyLeft: false, isColdStart: false,
                routeName: "버스 출근", now: kst(6, 0)
            ).schedule)
        #expect(alert.body == "버스 출근 · 08:00 출발 권장 · 09:00 도착 목표")
        #expect(DepartureAlertPlanner.needsRouteName(1, in: Sample.routes + [Sample.toWorkByBus]))
        #expect(!DepartureAlertPlanner.needsRouteName(1, in: Sample.routes))
    }

    @Test func orphansAreAlertsOfInactiveRoutes() {
        let ids = ["wio.departure.1.2026-09-28", "wio.departure.12.2026-09-28"]
        #expect(DepartureAlertPlanner.orphans(ids, routes: Sample.routes) == ["wio.departure.12.2026-09-28"])
    }

    /// 나서면 그날 남은 알림을 지운다 — 대안 경로의 것도. 이미 울린 것, 다른 방향, 다음 날 것은 그대로.
    @Test func leavingCancelsTheRestOfTodaysAlerts() {
        let scheduled = [
            "wio.departure.1.2026-09-28": kst(7, 55), "wio.departure.3.2026-09-28": kst(8, 10),
            "wio.departure.2.2026-09-28": kst(18, 0), "wio.departure.1.2026-09-29": kst(31, 55),
            "wio.departure.1.2026-09-28.2": kst(8, 35),
        ]
        let routes = Sample.routes + [Sample.toWorkByBus]
        #expect(
            DepartureAlertPlanner.alertsToCancel(
                leaving: Sample.toWork, at: kst(7, 40), routes: routes, scheduled: scheduled)
                == ["wio.departure.1.2026-09-28", "wio.departure.1.2026-09-28.2", "wio.departure.3.2026-09-28"])
        #expect(
            DepartureAlertPlanner.alertsToCancel(
                leaving: Sample.toWork, at: kst(8, 0), routes: routes, scheduled: scheduled)
                == ["wio.departure.1.2026-09-28.2", "wio.departure.3.2026-09-28"])
    }

    func nextRefresh(_ advice: DepartureAdvice?, left: Bool = false, now: Date) -> Date {
        planner.nextRefreshAt(advice: advice, alreadyLeft: left, now: now)
    }

    /// 목표 120분 전부터 목표까지 15분마다, 목표가 지나면 다음 날 창으로. 출발 시각이 지나도 멈추지 않는다 — 서버는 뒤차가
    /// 보이면 그 뒤에도 늦춰진 추천을 낸다.
    @Test func refreshSchedule() {
        #expect(nextRefresh(advice(), now: kst(5, 0)) == kst(7, 0))
        #expect(nextRefresh(advice(), now: kst(7, 10)) == kst(7, 25))
        #expect(nextRefresh(advice(), now: kst(7, 50)) == kst(8, 5))
        #expect(nextRefresh(advice(), now: kst(8, 0)) == kst(8, 15))
        #expect(nextRefresh(advice(), now: kst(8, 50)) == kst(9, 0))
        #expect(nextRefresh(advice(), now: kst(9, 0)) == kst(31, 0))
        #expect(nextRefresh(advice(), now: kst(19, 0)) == kst(31, 0))
        #expect(nextRefresh(nil, now: kst(5, 0)) == kst(6, 0))
    }

    /// 나섰으면 오늘은 더 알릴 것이 없다.
    @Test func refreshMovesToTheNextDayOnceLeft() {
        #expect(nextRefresh(advice(), left: true, now: kst(7, 40)) == kst(31, 0))
        #expect(nextRefresh(advice(), left: true, now: kst(8, 30)) == kst(31, 0))
        // 어제 나선 것은 오늘 조회를 막지 않는다 (`latest`가 아직 어제 것).
        #expect(nextRefresh(advice(), left: true, now: kst(31, 10)) == kst(31, 25))
    }

    /// 다음 날 창에 들어왔는데 서버가 아직 새로 계산하지 않았다(`latest`는 어제 것). 하루를 건너뛰지 않고 계속 본다.
    @Test func staleRecommendationKeepsPollingInsideTodaysWindow() {
        #expect(nextRefresh(advice(), now: kst(31, 0)) == kst(31, 15))
        #expect(nextRefresh(advice(), now: kst(32, 50)) == kst(33, 0))
        // 주말처럼 추천이 없는 날은 그날 목표 시각이 지나면 또 다음 날로 넘어간다.
        #expect(nextRefresh(advice(), now: kst(33, 0)) == kst(55, 0))
    }
}

@Suite("ColdStart")
struct ColdStartTests {
    @Test func v1IsAlwaysColdStart() {
        #expect(ColdStart.isColdStart(modelVersion: "v1", transitLegIds: [2], samplesByLeg: [2: 50]))
    }

    @Test func anyLegBelowFiveSamplesIsColdStart() {
        #expect(ColdStart.isColdStart(modelVersion: "v2", transitLegIds: [2, 5], samplesByLeg: [2: 9, 5: 4]))
        #expect(!ColdStart.isColdStart(modelVersion: "v2", transitLegIds: [2, 5], samplesByLeg: [2: 9, 5: 5]))
        #expect(ColdStart.isColdStart(modelVersion: "v2", transitLegIds: [2], samplesByLeg: [:]))
    }

    func advice(modelVersion: String = "v2", samples: Int?) -> DepartureAdvice {
        DepartureAdvice(
            routeId: 1, recommendedLeaveHomeAt: kst(8, 0), targetArrivalAt: kst(9, 0), catchProbability: 0.9,
            modelVersion: modelVersion, minTransitSampleCount: samples)
    }

    @Test func serverSampleCountWinsOverTheHistoryHeuristic() {
        // 이력으로는 넉넉해도 모델이 기본값으로 내려간 입력을 썼다(0) — 콜드스타트다.
        #expect(ColdStart.isColdStart(advice(samples: 0), transitLegIds: [2], samplesByLeg: [2: 50]))
        #expect(ColdStart.isColdStart(advice(samples: 4), transitLegIds: [2], samplesByLeg: [2: 50]))
        // 이력에는 아직 없어도(보정 행이 다른 밴드를 합친 값) 서버가 5 이상이라면 콜드스타트가 아니다.
        #expect(!ColdStart.isColdStart(advice(samples: 5), transitLegIds: [2], samplesByLeg: [:]))
    }

    @Test func missingServerCountFallsBackToTheHistoryHeuristic() {
        #expect(ColdStart.isColdStart(advice(samples: nil), transitLegIds: [2, 5], samplesByLeg: [2: 9, 5: 4]))
        #expect(!ColdStart.isColdStart(advice(samples: nil), transitLegIds: [2, 5], samplesByLeg: [2: 9, 5: 5]))
        // TRANSIT 구간이 없는 경로는 서버도 값을 주지 않고, 휴리스틱도 콜드스타트로 보지 않는다.
        #expect(!ColdStart.isColdStart(advice(samples: nil), transitLegIds: [], samplesByLeg: [:]))
    }

    @Test func v1IsColdStartEvenWithAServerCount() {
        #expect(ColdStart.isColdStart(advice(modelVersion: "v1", samples: 30), transitLegIds: [2], samplesByLeg: [:]))
    }

    @Test func adviceCarriesTheServerCount() throws {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            Timestamp.parse(try decoder.singleValueContainer().decode(String.self))!
        }
        let json = """
            {"recommendedLeaveHomeAt":"2026-09-27T23:00:00Z","targetArrivalAt":"2026-09-28T00:00:00Z",
             "catchProbability":0.9,"bufferSeconds":300,"modelVersion":"v2","computedAt":"2026-09-27T21:00:00Z",
             "minTransitSampleCount":7}
            """
        let recommendation = try decoder.decode(DepartureRecommendation.self, from: Data(json.utf8))
        #expect(DepartureAdvice(routeId: 1, recommendation) == advice(samples: 7))
    }

    @Test func countsAttemptsWithAnObservedDeparture() throws {
        let json = """
            [{"id":31,"routeId":1,"tripDate":"2026-09-28","createdAt":"2026-09-27T22:31:06Z","boardingAttempts":[
              {"id":1,"tripId":31,"routeLegId":2,"attemptSeq":1,"vehicleActualDepartureAt":"2026-09-27T22:43:00Z",
               "result":"MISSED","createdAt":"2026-09-27T22:38:40Z"},
              {"id":2,"tripId":31,"routeLegId":2,"attemptSeq":2,"vehicleActualDepartureAt":"2026-09-27T22:58:00Z",
               "result":"CAUGHT","createdAt":"2026-09-27T22:38:40Z"},
              {"id":3,"tripId":31,"routeLegId":5,"attemptSeq":1,"result":"CAUGHT","createdAt":"2026-09-27T22:38:40Z"}]}]
            """
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            Timestamp.parse(try decoder.singleValueContainer().decode(String.self))!
        }
        let trips = try decoder.decode([CommuteTrip].self, from: Data(json.utf8))
        #expect(ColdStart.samplesByLeg(trips) == [2: 2])
    }
}

@Suite("DepartureAlertPlanner.alreadyLeft")
struct AlreadyLeftTests {
    /// 2026-09-28 08:00 출발 권장.
    let advice = DepartureAdvice(
        routeId: 1, recommendedLeaveHomeAt: kst(8, 0), targetArrivalAt: kst(9, 0), catchProbability: 0.9,
        modelVersion: "v2")

    func serverTrip(routeId: Int64, tripDate: String, arrived: Bool = true) throws -> CommuteTrip {
        let arrival = arrived ? #""arrivedDestinationAt":"2026-09-27T23:50:00Z","# : ""
        let json = """
            {"id":31,"routeId":\(routeId),"tripDate":"\(tripDate)","createdAt":"2026-09-27T22:31:06Z",\(arrival)
             "boardingAttempts":[]}
            """
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .custom { decoder in
            Timestamp.parse(try decoder.singleValueContainer().decode(String.self))!
        }
        return try decoder.decode(CommuteTrip.self, from: Data(json.utf8))
    }

    @Test func nothingRecordedThatDay() throws {
        let yesterday = try serverTrip(routeId: 1, tripDate: "2026-09-27")
        let otherRoute = try serverTrip(routeId: 2, tripDate: "2026-09-28")
        #expect(
            !DepartureAlertPlanner.alreadyLeft(
                for: advice, routes: Sample.routes, serverTrips: [yesterday, otherRoute], recorder: RecorderState()))
    }

    @Test func serverAlreadyHasTheTrip() throws {
        let today = try serverTrip(routeId: 1, tripDate: "2026-09-28")
        #expect(
            DepartureAlertPlanner.alreadyLeft(
                for: advice, routes: Sample.routes, serverTrips: [today], recorder: RecorderState()))
    }

    /// 나갔다가 돌아와 접은 기록은 서버에 `leftHomeAt`만 남는다. 그것으로 그날 알림을 끄지 않는다.
    @Test func abandonedServerTripDoesNotCount() throws {
        let abandoned = try serverTrip(routeId: 1, tripDate: "2026-09-28", arrived: false)
        #expect(
            !DepartureAlertPlanner.alreadyLeft(
                for: advice, routes: Sample.routes, serverTrips: [abandoned], recorder: RecorderState()))
    }

    /// 같은 집에서 다른 출근 경로로 이미 나섰다.
    @Test func leavingByAnAlternativeRouteCounts() throws {
        let other = try serverTrip(routeId: 3, tripDate: "2026-09-28")
        #expect(
            DepartureAlertPlanner.alreadyLeft(
                for: advice, routes: Sample.routes + [Sample.toWorkByBus], serverTrips: [other],
                recorder: RecorderState()))
    }

    /// 지하에서 나서 trip 생성이 아직 outbox에만 있어도 이미 나선 것이다.
    @Test func localTripInProgressCounts() {
        var recorder = Sample.recorder(at: kst(7, 0))
        _ = recorder.handle(.regionExited(Sample.homeRegion, at: kst(7, 30)))
        #expect(
            DepartureAlertPlanner.alreadyLeft(
                for: advice, routes: Sample.routes, serverTrips: [], recorder: recorder.state))
    }

    @Test func localTripEndedThatDayCounts() {
        var state = RecorderState()
        state.lastTripEndedAt[1] = kst(7, 40)
        #expect(
            DepartureAlertPlanner.alreadyLeft(for: advice, routes: Sample.routes, serverTrips: [], recorder: state))
        state.lastTripEndedAt[1] = kst(-5, 0)  // 전날 KST 19:00
        #expect(
            !DepartureAlertPlanner.alreadyLeft(for: advice, routes: Sample.routes, serverTrips: [], recorder: state))
    }
}
