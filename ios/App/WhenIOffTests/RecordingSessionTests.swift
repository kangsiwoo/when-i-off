import Foundation
import Testing
import WhenIOffKit
import WhenIOffRecorder

@testable import WhenIOff

/// 어댑터가 판단 없이 번역만 하는지: 사건 → 상태기계 → 효과 실행 → 저장 → 전송.
@MainActor
@Suite("RecordingSession")
struct RecordingSessionTests {
    let directory: URL
    let clock = Clock(kst(7, 0))
    let location = FakeLocation()
    let notifier = FakeNotifier()

    init() throws {
        directory = try temporaryDirectory()
    }

    func makeSession() throws -> RecordingSession {
        let outbox = try OutboxDriver(
            store: FileOutboxStore(file: JSONFile(directory: directory, name: "outbox")),
            clock: { [clock] in clock.now })
        return try RecordingSession(
            file: JSONFile(directory: directory, name: "recording"), outbox: outbox, location: location,
            notifier: notifier, clock: { [clock] in clock.now })
    }

    func region(_ role: RegionRole, _ session: RecordingSession) -> String {
        session.snapshot.plan.regions.first { $0.roles.contains(role) }!.identifier
    }

    @Test func routesRegisterOnlyChangedRegions() throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        #expect(Set(location.started) == Set(session.snapshot.plan.regions.map(\.identifier)))
        #expect(location.stopped.isEmpty)

        location.started = []
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        #expect(location.started.isEmpty)
        #expect(location.stopped.isEmpty)

        session.updateRoutes([], names: [:])
        #expect(location.regions.isEmpty)
    }

    @Test func eventsBecomeOutboxCommandsAndSurviveRelaunch() throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])

        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))
        #expect(location.updating)
        #expect(session.outbox.summary.pendingCount == 1)

        session.handle(.regionEntered(region(.boardStop(routeId: 1, legId: Sample.gtxLegId), session), at: kst(7, 40)))
        #expect(notifier.prompts[Sample.gtxLegId]?.attemptSeq == 1)

        session.handle(.userMissed(legId: Sample.gtxLegId, attemptSeq: 1, at: kst(7, 45), departedAt: nil, notes: nil))
        #expect(notifier.prompts[Sample.gtxLegId]?.attemptSeq == 2)

        // 앱이 죽었다가 다시 깨어나도 같은 trip을 이어서 기록한다.
        let relaunched = try makeSession()
        #expect(relaunched.state == session.state)
        #expect(relaunched.outbox.summary.pendingCount == session.outbox.summary.pendingCount)

        relaunched.handle(.userCaught(legId: Sample.gtxLegId, attemptSeq: 2, at: kst(7, 58), departedAt: nil))
        #expect(notifier.prompts[Sample.gtxLegId] == nil)
        relaunched.handle(.regionEntered(region(.destination(routeId: 1), relaunched), at: kst(8, 40)))
        #expect(!location.updating)
        #expect(relaunched.state.trip == nil)
    }

    /// 기록 도중 죽었다가 지역 사건으로 다시 떴다. 위치 갱신은 프로세스와 함께 사라졌으니 다시 켠다.
    @Test func relaunchDuringATripTurnsGpsBackOn() throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        session.resume()
        #expect(!location.updating)
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))

        location.updating = false
        try makeSession().resume()
        #expect(location.updating)
    }

    @Test func staleCancelFromAnOldNotificationIsIgnored() throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))

        session.handle(.userCancelledTrip(TripKey(routeId: 1, leftHomeAt: kst(-5, 0)), at: kst(7, 31)))
        #expect(session.state.trip != nil)

        session.handle(.userCancelledTrip(nil, at: kst(7, 32)))
        #expect(session.state.trip == nil)
        #expect(session.outbox.summary.pendingCount == 0)
    }

    @Test func outboxSendsInOrderOnceAClientIsSet() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))
        session.handle(.regionEntered(region(.boardStop(routeId: 1, legId: Sample.gtxLegId), session), at: kst(7, 40)))
        #expect(session.outbox.summary.pendingCount == 2)

        let transport = FakeTransport()
        transport.responses = [
            "POST /api/v1/commute-trips": FakeTransport.json(
                201,
                #"{"id":31,"routeId":1,"tripDate":"2026-09-28","leftHomeAt":"2026-09-27T22:30:00Z","#
                    + #""createdAt":"2026-09-27T22:30:01Z","boardingAttempts":[]}"#),
            "POST /api/v1/commute-trips/31/boarding-attempts": FakeTransport.json(
                200,
                #"{"id":7,"tripId":31,"routeLegId":2,"attemptSeq":1,"result":"UNKNOWN","#
                    + #""createdAt":"2026-09-27T22:40:01Z"}"#),
        ]
        session.outbox.client = AppConfiguration(baseURL: URL(string: "http://wio.test"), debugAPIToken: nil)
            .client(token: "t", transport: transport)
        await session.outbox.flush()

        #expect(
            transport.requests.map(\.url.path) == [
                "/api/v1/commute-trips", "/api/v1/commute-trips/31/boarding-attempts",
            ])
        #expect(session.outbox.summary.pendingCount == 0)
        #expect(session.outbox.outbox.tripId(for: TripKey(routeId: 1, leftHomeAt: kst(7, 30))) == 31)
    }

    /// 서버에 이미 만들어진 trip을 취소하면 대기 명령은 버리고 서버 trip을 지운다 (#88).
    @Test func cancellingACreatedTripDeletesItOnTheServer() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))

        let transport = FakeTransport()
        transport.responses = [
            "POST /api/v1/commute-trips": FakeTransport.json(
                201,
                #"{"id":31,"routeId":1,"tripDate":"2026-09-28","leftHomeAt":"2026-09-27T22:30:00Z","#
                    + #""createdAt":"2026-09-27T22:30:01Z","boardingAttempts":[]}"#),
            "DELETE /api/v1/commute-trips/31": HTTPResponse(status: 204, body: Data()),
        ]
        session.outbox.client = AppConfiguration(baseURL: URL(string: "http://wio.test"), debugAPIToken: nil)
            .client(token: "t", transport: transport)
        await session.outbox.flush()

        session.handle(.userCancelledTrip(nil, at: kst(7, 32)))
        await session.outbox.flush()

        #expect(transport.requests.map(\.method) == ["POST", "DELETE"])
        #expect(transport.requests.last?.url.path == "/api/v1/commute-trips/31")
        #expect(session.outbox.summary.pendingCount == 0)
        #expect(session.outbox.summary.deadLetters.isEmpty)
        #expect(session.outbox.outbox.tripId(for: TripKey(routeId: 1, leftHomeAt: kst(7, 30))) == nil)
    }

    @Test func offlineKeepsCommandsForRetry() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))

        let transport = FakeTransport()  // 응답이 없으면 연결 실패
        session.outbox.client = AppConfiguration(baseURL: URL(string: "http://wio.test"), debugAPIToken: nil)
            .client(token: "t", transport: transport)
        await session.outbox.flush()

        #expect(transport.requests.count == 1)
        #expect(session.outbox.summary.pendingCount == 1)
        #expect(session.outbox.summary.nextRetryAt == kst(7, 0, 5))
    }

    /// 토큰은 맞는데 서버가 잠시 401을 줬다(배포 실수). 멈춘 채로 두지 않고, 조회가 되면 다시 보낸다.
    @Test func pausedOutboxResumesOnceTheTokenWorksAgain() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))
        let transport = FakeTransport()
        transport.responses = ["POST /api/v1/commute-trips": FakeTransport.json(401, #"{"status":401}"#)]
        session.outbox.client = makeClient(transport)
        await session.outbox.flush()
        #expect(session.outbox.summary.paused)
        #expect(session.outbox.summary.pendingCount == 1)

        transport.responses = [
            "POST /api/v1/commute-trips": FakeTransport.json(
                201,
                #"{"id":31,"routeId":1,"tripDate":"2026-09-28","createdAt":"2026-09-27T22:30:01Z","#
                    + #""boardingAttempts":[]}"#)
        ]
        session.outbox.resumeIfPaused()
        await session.outbox.flush()
        #expect(!session.outbox.summary.paused)
        #expect(session.outbox.summary.pendingCount == 0)
    }

    func makeClient(_ transport: FakeTransport) -> APIClient? {
        AppConfiguration(baseURL: URL(string: "https://wio.test"), debugAPIToken: nil)
            .client(token: "t", transport: transport)
    }

    static let latestPath = "GET /api/v1/commute-routes/1/recommendation/latest"

    /// 2026-09-28 09:00 도착 추천. 출발 시각은 UTC로 준다.
    func recommendation(leave: String) -> HTTPResponse {
        FakeTransport.json(
            200,
            #"{"recommendedLeaveHomeAt":"\#(leave)","targetArrivalAt":"2026-09-28T00:00:00Z","#
                + #""catchProbability":0.91,"bufferSeconds":120,"modelVersion":"v2","#
                + #""computedAt":"2026-09-27T20:00:00Z"}"#)
    }

    /// 2026-09-28 08:00 출발, 09:00 도착 추천.
    func recommending() -> FakeTransport {
        let transport = FakeTransport()
        transport.responses = [
            Self.latestPath: recommendation(leave: "2026-09-27T23:00:00Z"),
            "GET /api/v1/commute-trips": FakeTransport.json(200, "[]"),
        ]
        return transport
    }

    /// 알림보다 먼저 나섰으면 걷는 중에 울리지 않게 지운다. 그 기록을 취소하면(잘못 시작) 다시 예약한다.
    @Test func leavingEarlyCancelsTheAlertAndCancellingTheTripBringsItBack() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        let client = try #require(makeClient(recommending()))
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        #expect(notifier.alerts.count == 1)

        var ended = 0
        session.onTripEnded = { ended += 1 }
        clock.now = kst(7, 30)
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(7, 30)))
        #expect(notifier.alerts.isEmpty)
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        #expect(notifier.alerts.isEmpty)
        #expect(ended == 0)

        session.handle(.userCancelledTrip(nil, at: kst(7, 32)))
        #expect(ended == 1)
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        #expect(notifier.alerts["wio.departure.1.2026-09-28"]?.fireAt == kst(7, 55))
    }

    /// 조회가 실패해도 다음 조회는 이어진다 (끊기면 앱을 열 때까지 알림이 없다). 예약은 그대로 둔다.
    @Test func failedRefreshKeepsTheAlertAndTriesAgain() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        let transport = recommending()
        let client = try #require(makeClient(transport))
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)

        transport.responses["GET /api/v1/commute-routes/1/recommendation/latest"] = FakeTransport.json(
            502, "Bad Gateway")
        #expect(await session.refreshDepartureAlerts(client: client, scheduler: notifier) == kst(7, 15))
        transport.responses = [:]
        #expect(await session.refreshDepartureAlerts(client: client, scheduler: notifier) == kst(7, 15))
        #expect(notifier.alerts.count == 1)
    }

    /// 끈 경로의 알림은 지운다.
    @Test func alertOfADeactivatedRouteIsRemoved() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        let client = try #require(makeClient(recommending()))
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        #expect(notifier.alerts.count == 1)

        session.updateRoutes([], names: [:])
        #expect(await session.refreshDepartureAlerts(client: client, scheduler: notifier) == nil)
        #expect(notifier.alerts.isEmpty)
    }

    /// 플래너가 만든 경로(#105)를 받아 지역을 걸고, TAGO에 이은 뒤(#107) 옮겨진 정류장만 다시 건다.
    /// 구간 id는 그대로라 기록이 이어진다.
    @Test func plannerRouteLinkedToTagoMovesOnlyItsStops() async throws {
        func detail(stdgCd: String, stopId: Int, lat: Double) -> String {
            let line =
                #"{"id":\#(stopId),"mode":"BUS","name":"9999","stdgCd":"\#(stdgCd)","externalId":"R1","#
                + #""hasRealtimeApi":\#(stdgCd == "00001"),"createdAt":"2026-09-01T00:00:00Z"}"#
            func stop(_ id: Int, _ name: String, _ lat: Double) -> String {
                #"{"id":\#(id),"mode":"BUS","name":"\#(name)","lat":\#(lat),"lng":127.11,"stdgCd":"\#(stdgCd)","#
                    + #""externalId":"S\#(id)","createdAt":"2026-09-01T00:00:00Z"}"#
            }
            return #"{"route":\#(route),"legs":["#
                + #"{"id":20,"seqOrder":1,"legType":"WALK","startLat":37.199,"startLng":127.099,"endLat":37.21,"#
                + #""endLng":127.11,"signalCrossings":[]},"#
                + #"{"id":21,"seqOrder":2,"legType":"TRANSIT","transitLineId":\#(stopId),"boardStopId":\#(stopId),"#
                + #""alightStopId":99,"plannedTravelSec":900,"transitLine":\#(line),"#
                + #""boardStop":\#(stop(stopId, "가상정류장", lat)),"alightStop":\#(stop(99, "가상하차", 37.48)),"#
                + #""signalCrossings":[]},"#
                + #"{"id":22,"seqOrder":3,"legType":"WALK","startLat":37.48,"startLng":127.11,"endLat":37.489,"#
                + #""endLng":127.105,"signalCrossings":[]}]}"#
        }
        let route =
            #"{"id":7,"name":"평일 출근","direction":"TO_WORK","originLat":37.199,"originLng":127.099,"#
            + #""destinationLat":37.489,"destinationLng":127.105,"isActive":true,"#
            + #""defaultTargetArrivalTime":"09:00:00","defaultTargetDayTypes":["WEEKDAY"],"#
            + #""createdAt":"2026-09-01T00:00:00Z"}"#
        let session = try makeSession()
        let transport = FakeTransport()
        let client = try #require(makeClient(transport))

        transport.responses = [
            "GET /api/v1/commute-routes": FakeTransport.json(200, "[\(route)]"),
            "GET /api/v1/commute-routes/7": FakeTransport.json(
                200, detail(stdgCd: "ODSAY-P1", stopId: 31, lat: 37.21)),
        ]
        var fetched = try await fetchActiveRoutes(client)
        session.updateRoutes(fetched.routes, names: fetched.names)
        #expect(location.started.sorted() == ["wio.a.7.21", "wio.b.7.21", "wio.d.7", "wio.o.7"])

        location.started = []
        transport.responses["GET /api/v1/commute-routes/7"] = FakeTransport.json(
            200, detail(stdgCd: "00001", stopId: 41, lat: 37.2103))
        fetched = try await fetchActiveRoutes(client)
        session.updateRoutes(fetched.routes, names: fetched.names)
        #expect(location.stopped == ["wio.b.7.21"])
        #expect(location.started == ["wio.b.7.21"])
    }

    @Test func departureAlertIsScheduledOnceAndNotRepeatedAfterItFired() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        let client = try #require(makeClient(recommending()))

        let next = await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        let alert = try #require(notifier.alerts["wio.departure.1.2026-09-28"])
        #expect(alert.fireAt == kst(7, 55))
        // 데이터가 없는 구간이 있어 콜드스타트 문구가 붙는다.
        #expect(alert.body.hasSuffix("아직 데이터가 적어 보수적으로 추천했어요"))
        // 목표 도착 120분 전(07:00)부터 15분마다 다시 조회한다.
        #expect(next == kst(7, 15))

        // 울린 뒤 사용자가 지워서 OS 목록에 없어도 다시 예약하지 않는다.
        notifier.alerts = [:]
        clock.now = kst(7, 56)
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        #expect(notifier.alerts.isEmpty)
    }

    /// 이르게 울린 뒤 추천이 뒤로 밀리면 바뀐 시각에 한 번 더 울린다. 첫 출발 시각이 지나도 새 추천을 계속 찾아야 하고,
    /// 그 사이 앱이 죽었다 떠도 무엇을 알렸는지 기억해야 한다.
    @Test func recommendationMovedLaterAfterTheAlertRangRingsAgain() async throws {
        let first = try makeSession()
        first.updateRoutes([Sample.toWork], names: [1: "출근"])
        let transport = recommending()
        let client = try #require(makeClient(transport))
        await first.refreshDepartureAlerts(client: client, scheduler: notifier)

        notifier.alerts = [:]  // 07:55에 울렸다
        clock.now = kst(8, 1)
        #expect(await first.refreshDepartureAlerts(client: client, scheduler: notifier) == kst(8, 16))
        #expect(notifier.alerts.isEmpty)

        let session = try makeSession()
        clock.now = kst(8, 16)
        transport.responses[Self.latestPath] = recommendation(leave: "2026-09-27T23:40:00Z")
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        let alert = try #require(notifier.alerts.values.first)
        #expect(notifier.alerts.count == 1)
        #expect(alert.fireAt == kst(8, 35))
        #expect(alert.body.hasPrefix("출발 시각이 늦춰졌어요: 08:00 → 08:40"))

        // 정정 알림을 기다리는 중에 나서면 그것도 지운다.
        session.handle(.regionExited(region(.origin(routeId: 1), session), at: kst(8, 20)))
        #expect(notifier.alerts.isEmpty)
    }

    /// 추천을 받아 오는 몇 초 사이에 알림이 울렸다. 조회 전에 읽은 "예약돼 있음"을 믿으면 1분 차이로 또 울린다.
    @Test func alertThatRingsDuringTheRefreshIsNotScheduledAgain() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        let transport = recommending()
        let client = try #require(makeClient(transport))
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        let scheduled = notifier.alerts

        clock.now = kst(7, 54, 58)
        transport.responses[Self.latestPath] = recommendation(leave: "2026-09-27T23:01:00Z")
        transport.onSend = { [clock] in clock.now = clock.now.addingTimeInterval(2) }
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)
        #expect(notifier.alerts == scheduled)
    }

    /// 알림이 말한 출발 시각을 저장하기 전 버전의 파일. 읽지 못하면 진행 중인 기록까지 옆으로 치워진다.
    @Test func stateSavedByThePreviousVersionStillLoads() async throws {
        let session = try makeSession()
        session.updateRoutes([Sample.toWork], names: [1: "출근"])
        let client = try #require(makeClient(recommending()))
        await session.refreshDepartureAlerts(client: client, scheduler: notifier)

        let url = directory.appendingPathComponent("recording.json")
        var json = try #require(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        #expect(json.removeValue(forKey: "departureAlertLeaveAt") != nil)
        try JSONSerialization.data(withJSONObject: json).write(to: url)

        let updated = try makeSession()
        #expect(AppPaths.unreadableFiles(in: directory).isEmpty)
        #expect(updated.snapshot.routes == [Sample.toWork])
        #expect(updated.snapshot.departureAlerts == ["wio.departure.1.2026-09-28": kst(7, 55)])
    }
}
