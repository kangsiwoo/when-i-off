import { screen, within } from "@testing-library/react";
import { beforeEach, describe, expect, it } from "vitest";
import type { CommuteRouteDetail, LegArrivalAccuracy, RouteCalibration } from "../api/client";
import { setToken } from "../auth/token";
import { calibration, detail } from "../test/fixtures";
import { BASE, json, renderApp } from "../test/render";

beforeEach(() => setToken("devtoken"));

const LEG_ID = 12;

/** fixture의 GTX 구간을 지어낸 버스로 바꾼다. 이 패널은 버스 구간에만 나온다. */
const busDetail: CommuteRouteDetail = {
  ...detail,
  legs: detail.legs.map((leg) =>
    leg.id === LEG_ID && leg.transitLine
      ? { ...leg, transitLine: { ...leg.transitLine, mode: "BUS", name: "가상 100" } }
      : leg,
  ),
};

const busCalibration: RouteCalibration = {
  ...calibration,
  legs: calibration.legs.map((leg) =>
    leg.routeLegId === LEG_ID
      ? {
          ...leg,
          transitLineName: "가상 100",
          boardStopName: "가상 정류장 A",
          alightStopName: "가상 정류장 B",
        }
      : leg,
  ),
};

const accuracy: LegArrivalAccuracy = {
  routeLegId: LEG_ID,
  generatedAt: "2026-10-01T00:00:00Z",
  realtime: true,
  pollingIdle: false,
  lastPolledAt: "2026-09-30T23:57:00Z",
  lastPollVehicleCount: 2,
  pollsLast24h: 180,
  recentArrivals: [
    {
      arrivedAt: "2026-09-30T23:41:30Z",
      lastSeenAt: "2026-09-30T23:41:00Z",
      goneAt: "2026-09-30T23:42:00Z",
    },
    {
      arrivedAt: "2026-09-30T23:20:30Z",
      lastSeenAt: "2026-09-30T23:20:00Z",
      goneAt: "2026-09-30T23:21:00Z",
    },
  ],
  leadTimeRows: [
    {
      leadStartSec: 0,
      leadEndSec: 120,
      biasSec: -10,
      stddevSec: 25,
      sampleCount: 4,
      updatedAt: "2026-09-30T18:00:00Z",
    },
    {
      leadStartSec: 600,
      leadEndSec: 900,
      biasSec: 60,
      stddevSec: 120,
      sampleCount: 5,
      updatedAt: "2026-09-30T18:00:00Z",
    },
  ],
};

type Respond = () => Response | Promise<Response>;

function open(respond: Respond, route: CommuteRouteDetail = busDetail) {
  return renderApp("/routes/7/calibration", (req) => {
    if (req.url.endsWith("/arrival-accuracy")) return respond();
    return req.url.endsWith("/calibration") ? json(busCalibration) : json(route);
  });
}

const panel = async () =>
  within(await screen.findByRole("region", { name: "도착 수집과 예측 정확도" }));

describe("arrival accuracy panel (#118)", () => {
  it("shows live collection, error by time to arrival and recent arrivals for a bus leg", async () => {
    const { fetch } = open(() => json(accuracy));
    const p = await panel();

    expect(await p.findByText("수집 중")).toBeInTheDocument();
    expect(fetch.mock.calls.map((c) => c[0].url)).toContain(
      `${BASE}/api/v1/route-legs/${LEG_ID}/arrival-accuracy`,
    );
    expect(p.getByText(/^3분 전/)).toHaveTextContent("그때 오고 있던 차 2대");
    expect(p.getByText("180번 조회")).toBeInTheDocument();

    const rows = within(p.getByRole("table", { name: "남은 시간별 예측 오차" })).getAllByRole(
      "row",
    );
    expect(rows).toHaveLength(3); // header + 2
    expect(rows[1]).toHaveTextContent("도착 0~2분 전평균 10초 일찍 옴±25초4대 신뢰도 낮음");
    expect(rows[1]).toHaveClass("low-sample");
    // 기준(5대)에 딱 맞으면 낮음이 아니다.
    expect(rows[2]).toHaveTextContent("도착 10~15분 전평균 1분 늦게 옴±2분5대");
    expect(rows[2]).not.toHaveClass("low-sample");
    expect(within(rows[2]!).queryByText("신뢰도 낮음")).toBeNull();

    expect(p.getByText(/갱신 2026\. 10\. 1\. 오전 3:00/)).toBeInTheDocument();

    const arrivals = within(p.getByRole("table", { name: "최근 도착" }));
    expect(arrivals.getByText("2026-10-01")).toBeInTheDocument();
    expect(arrivals.getByText("08:41 · 08:20")).toBeInTheDocument();
    expect(p.getByText(/실제와 최대 30초 다를 수 있습니다/)).toBeInTheDocument();
  });

  it("shows loading until the response arrives, with the rest of the page already there", async () => {
    open(() => new Promise<Response>(() => {}));
    const p = await panel();
    expect(p.getByText("불러오는 중…")).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "예측 오차" })).toBeInTheDocument();
  });

  it("keeps an API error inside the panel", async () => {
    open(() =>
      json({ title: "Not Found", status: 404, detail: `route leg ${LEG_ID} not found` }, 404),
    );
    const p = await panel();
    expect(await p.findByRole("alert")).toHaveTextContent(`route leg ${LEG_ID} not found`);
    expect(screen.getByRole("table", { name: "예측 오차" })).toBeInTheDocument();
  });

  it("explains each empty part when a linked leg has no data yet", async () => {
    open(() =>
      json({
        routeLegId: LEG_ID,
        generatedAt: "2026-10-01T00:00:00Z",
        realtime: true,
        pollingIdle: false,
        pollsLast24h: 0,
        recentArrivals: [],
        leadTimeRows: [],
      }),
    );
    const p = await panel();
    expect(await p.findByText("아직 조회 없음")).toBeInTheDocument();
    expect(p.getByText(/성공한 조회가 아직 한 번도 없습니다/)).toBeInTheDocument();
    expect(p.queryByText("마지막 조회")).toBeNull();
    expect(p.getByText(/아직 계산한 오차가 없습니다/)).toBeInTheDocument();
    expect(p.getByText("아직 도착한 것으로 추정한 차가 없습니다.")).toBeInTheDocument();
    expect(p.queryByRole("table")).toBeNull();
  });

  it("tells resting between windows apart from being stopped for a day", async () => {
    open(() => json({ ...accuracy, lastPolledAt: "2026-09-30T19:00:00Z", pollingIdle: true }));
    const p = await panel();
    expect(await p.findByText("쉬는 중")).toBeInTheDocument();
    expect(p.getByText(/^5시간 전/)).toBeInTheDocument();
    expect(p.getByRole("link", { name: "운영" })).toHaveAttribute("href", "/ops");
  });

  it("does not call it resting when polling should be running", async () => {
    open(() => json({ ...accuracy, lastPolledAt: "2026-09-30T23:30:00Z" }));
    const p = await panel();
    expect(await p.findByText("멈춤")).toBeInTheDocument();
    expect(p.getByText(/10분 넘게 성공한 조회가 없습니다/)).toBeInTheDocument();
    expect(p.queryByText(/쉬는 것이 정상/)).toBeNull();
  });

  it("warns when nothing was collected for over 24 hours", async () => {
    open(() => json({ ...accuracy, lastPolledAt: "2026-09-28T00:00:00Z", pollsLast24h: 0 }));
    const p = await panel();
    expect(await p.findByText("멈춤")).toBeInTheDocument();
    expect(p.getByText(/24시간 넘게 성공한 조회가 없습니다/)).toBeInTheDocument();
  });

  it("only points to the realtime link when the bus is not linked", async () => {
    open(() =>
      json({
        routeLegId: LEG_ID,
        generatedAt: "2026-10-01T00:00:00Z",
        realtime: false,
        pollingIdle: false,
        pollsLast24h: 0,
        recentArrivals: [],
        leadTimeRows: [],
      }),
    );
    const p = await panel();
    expect(await p.findByText("수집 안 함")).toBeInTheDocument();
    expect(p.getByRole("link", { name: "경로 상세" })).toHaveAttribute("href", "/routes/7");
    expect(p.queryByRole("heading", { name: "최근 도착" })).toBeNull();
  });

  it("does not ask for a leg that is not a bus", async () => {
    const { fetch } = open(() => json(accuracy), detail);
    await screen.findByRole("article", { name: "구간 2" });
    expect(screen.queryByRole("region", { name: "도착 수집과 예측 정확도" })).toBeNull();
    expect(fetch.mock.calls.some((c) => c[0].url.endsWith("/arrival-accuracy"))).toBe(false);
  });
});
