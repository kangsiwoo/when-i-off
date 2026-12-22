import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { beforeEach, describe, expect, it } from "vitest";
import type { CommuteRouteDetail, RealtimeLink, RouteLeg } from "../api/client";
import { setToken } from "../auth/token";
import { detail } from "../test/fixtures";
import { json, renderApp } from "../test/render";

beforeEach(() => setToken("devtoken"));

const stop = (id: number, name: string, stdgCd: string) => ({
  id,
  mode: "BUS" as const,
  name,
  lat: 37.19,
  lng: 127.07,
  stdgCd,
  createdAt: "2026-12-09T00:00:00Z",
});

function busLeg(stdgCd: string, externalId: string, hasRealtimeApi: boolean): RouteLeg {
  return {
    id: 21,
    seqOrder: 2,
    legType: "TRANSIT",
    transitLineId: 30,
    boardStopId: 31,
    alightStopId: 32,
    plannedTravelSec: 900,
    transitLine: {
      id: 30,
      mode: "BUS",
      name: "4108",
      stdgCd,
      externalId,
      hasRealtimeApi,
      createdAt: "2026-12-09T00:00:00Z",
    },
    boardStop: stop(31, "나루마을.월드반도", stdgCd),
    alightStop: stop(32, "예당마을.롯데캐슬", stdgCd),
    signalCrossings: [],
  };
}

const plannerDetail: CommuteRouteDetail = {
  ...detail,
  legs: [busLeg("ODSAY-P2", "233000270", false)],
};
const linkedDetail: CommuteRouteDetail = {
  ...detail,
  legs: [busLeg("31240", "GGB233000270", true)],
};

const result: RealtimeLink = {
  routeId: 7,
  linked: 1,
  legs: [
    {
      legId: 21,
      seqOrder: 2,
      lineName: "4108",
      status: "LINKED",
      message: "화성시 4108번에 연결했습니다",
      cityCode: "31240",
      routeId: "GGB233000270",
      boardStop: { name: "나루마을.월드반도", nodeId: "GGB233001448", distanceM: 28 },
      alightStop: { name: "예당마을.롯데캐슬", nodeId: "GGB233001281", distanceM: 20 },
    },
  ],
};

describe("realtime link (#107)", () => {
  it("links planner bus legs, shows the per-leg result and refetches the route", async () => {
    let current = plannerDetail;
    const { fetch } = renderApp("/routes/7", (req) => {
      const url = new URL(req.url);
      if (req.method === "POST" && url.pathname === "/api/v1/commute-routes/7/realtime-link") {
        current = linkedDetail;
        return json(result);
      }
      if (req.method === "GET" && url.pathname === "/api/v1/commute-routes/7") return json(current);
      throw new Error(`unexpected ${req.method} ${req.url}`);
    });

    const panel = await screen.findByRole("region", { name: "실시간 연결" });
    const p = within(panel);
    expect(p.getByText(/버스 1구간이 아직/)).toBeInTheDocument();
    fireEvent.click(p.getByRole("button", { name: "실시간 연결" }));

    expect(await p.findByRole("status")).toHaveTextContent("1구간을 이었습니다.");
    expect(p.getByText("연결함")).toBeInTheDocument();
    expect(p.getByText(/화성시 4108번에 연결했습니다/)).toBeInTheDocument();
    expect(p.getByText(/나루마을.월드반도\(28m\)/)).toBeInTheDocument();
    // 다시 받은 상세에는 플래너 구간이 없어 버튼이 사라지고, 결과는 남는다
    expect(p.queryByRole("button", { name: "실시간 연결" })).not.toBeInTheDocument();
    const gets = fetch.mock.calls.filter(
      ([r]) => r.method === "GET" && new URL(r.url).pathname === "/api/v1/commute-routes/7",
    );
    expect(gets.length).toBeGreaterThanOrEqual(2);
  });

  it("shows the backend's error when TAGO rejects the key", async () => {
    renderApp("/routes/7", (req) =>
      req.method === "POST"
        ? json(
            {
              type: "about:blank",
              title: "Bad Gateway",
              status: 502,
              detail: "TAGO 30: SERVICE_KEY_IS_NOT_REGISTERED_ERROR",
              tagoResultCode: "30",
            },
            502,
          )
        : json(plannerDetail),
    );

    const panel = await screen.findByRole("region", { name: "실시간 연결" });
    fireEvent.click(within(panel).getByRole("button", { name: "실시간 연결" }));

    expect(await within(panel).findByRole("alert")).toHaveTextContent(
      "SERVICE_KEY_IS_NOT_REGISTERED_ERROR",
    );
  });

  it("is hidden when no leg is a planner bus leg", async () => {
    renderApp("/routes/7", () => json(linkedDetail));

    expect(await screen.findByText("4108 (버스)")).toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "실시간 연결" })).not.toBeInTheDocument();
  });
});

// --- 연결이 도중에 실패하거나, 연결하는 동안 다른 화면으로 옮기는 경우 (#120). 이름·좌표는 지어낸 값이다. ---

const ROUTE_7 = "/api/v1/commute-routes/7";
const LINK_7 = `${ROUTE_7}/realtime-link`;

/** `base`번대 id를 쓰는 버스 구간. 플래너 행과 TAGO 행은 id만 다르고 이름은 같다. */
function testBusLeg(legId: number, seqOrder: number, stdgCd: string, base: number): RouteLeg {
  const leg = busLeg(stdgCd, `test-${base}`, stdgCd === "99999");
  return {
    ...leg,
    id: legId,
    seqOrder,
    transitLineId: base,
    boardStopId: base + 1,
    alightStopId: base + 2,
    transitLine: { ...leg.transitLine!, id: base, name: `시험 ${legId}번` },
    boardStop: stop(base + 1, "시험 정류장 가", stdgCd),
    alightStop: stop(base + 2, "시험 정류장 나", stdgCd),
  };
}

const walkLeg = detail.legs.find((l) => l.legType === "WALK")!;
const lastWalk: RouteLeg = { ...walkLeg, id: 13, seqOrder: 3, signalCrossings: [] };
const before: CommuteRouteDetail = {
  ...detail,
  legs: [walkLeg, testBusLeg(21, 2, "ODSAY-P2", 30), lastWalk],
};
const after: CommuteRouteDetail = {
  ...detail,
  legs: [walkLeg, testBusLeg(21, 2, "99999", 40), lastWalk],
};
const badGateway = () =>
  json({ title: "Bad Gateway", status: 502, detail: "TAGO 응답이 없습니다" }, 502);

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => (resolve = r));
  return { promise, resolve };
}

describe("realtime link that fails halfway (#120)", () => {
  it("refetches the route after an error and says some legs may already be linked", async () => {
    const legs = (first: string, second: string): CommuteRouteDetail => ({
      ...detail,
      legs: [testBusLeg(21, 2, first, 30), testBusLeg(22, 4, second, 50)],
    });
    let current = legs("ODSAY-P2", "ODSAY-P2");
    let attempt = 0;
    const { queryClient } = renderApp("/routes/7", (req) => {
      if (req.method === "GET") return json(current);
      attempt += 1;
      // 첫 시도: 앞 구간은 이어진 뒤 오류. 둘째 시도: 이어졌는데도 linked=0으로 답한다.
      current = attempt === 1 ? legs("99999", "ODSAY-P2") : legs("99999", "99999");
      return attempt === 1 ? badGateway() : json({ routeId: 7, linked: 0, legs: [] });
    });
    queryClient.setQueryData(["transit-lines", "test"], []);
    queryClient.setQueryData(["transit-stops", "test"], []);

    const p = within(await screen.findByRole("region", { name: "실시간 연결" }));
    expect(p.getByText(/버스 2구간이 아직/)).toBeInTheDocument();
    fireEvent.click(p.getByRole("button", { name: "실시간 연결" }));

    expect(await p.findByRole("alert")).toHaveTextContent("TAGO 응답이 없습니다");
    expect(p.getByText(/일부 구간은 이미 이어졌을 수 있습니다/)).toBeInTheDocument();
    expect(p.getByText(/버스 1구간이 아직/)).toBeInTheDocument();
    expect(queryClient.getQueryState(["transit-lines", "test"])?.isInvalidated).toBe(true);
    expect(queryClient.getQueryState(["transit-stops", "test"])?.isInvalidated).toBe(true);

    fireEvent.click(p.getByRole("button", { name: "실시간 연결" }));
    expect(await p.findByRole("status")).toHaveTextContent("이은 구간이 없습니다.");
    expect(p.queryByText(/구간이 아직/)).not.toBeInTheDocument();
  });

  it("does not carry one route's result over to another route", async () => {
    const other: CommuteRouteDetail = {
      route: { ...detail.route, id: 8, name: "다른 경로" },
      legs: before.legs,
    };
    const { router } = renderApp("/routes/8", (req) => {
      if (req.method === "POST") return badGateway();
      return json(new URL(req.url).pathname === ROUTE_7 ? before : other);
    });
    // 8번 상세를 캐시에 둔 채 7번으로 간다 — 돌아올 때 "불러오는 중"을 거치지 않는다.
    await screen.findByRole("heading", { name: "다른 경로" });
    await act(() => router.navigate("/routes/7"));
    await screen.findByRole("heading", { name: detail.route.name });
    fireEvent.click(await screen.findByRole("button", { name: "실시간 연결" }));
    expect(await screen.findByRole("alert")).toBeInTheDocument();

    await act(() => router.navigate("/routes/8"));
    expect(await screen.findByRole("heading", { name: "다른 경로" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "실시간 연결" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });
});

describe("leg editor and a running realtime link (#120)", () => {
  /** 연결 응답과 (원하면) 상세 응답을 테스트가 정한 때에 준다. */
  function setup() {
    const state = {
      current: before,
      link: deferred<Response>(),
      holdDetail: null as Promise<void> | null,
      saved: undefined as { legs: Record<string, unknown>[] } | undefined,
    };
    const app = renderApp("/routes/7", async (req) => {
      const { pathname } = new URL(req.url);
      if (req.method === "POST" && pathname === LINK_7) return state.link.promise;
      if (req.method === "PUT") {
        state.saved = (await req.json()) as typeof state.saved;
        return json(state.current);
      }
      if (pathname === "/api/v1/commute-routes") return json([detail.route]);
      if (pathname === ROUTE_7) {
        const body = state.current;
        await state.holdDetail;
        return json(body);
      }
      throw new Error(`unexpected ${req.method} ${req.url}`);
    });
    const detailGets = () =>
      app.fetch.mock.calls.filter(
        ([r]) => r.method === "GET" && new URL(r.url).pathname === ROUTE_7,
      ).length;
    return { state, detailGets, ...app };
  }

  const saveButton = () => screen.queryByRole("button", { name: "구간 저장" });

  it("waits for the link and its refetch, then saves the linked line and stops", async () => {
    const { state, detailGets, router } = setup();
    fireEvent.click(await screen.findByRole("button", { name: "실시간 연결" }));
    await act(() => router.navigate("/routes/7/edit"));
    // 편집 화면이 다시 받은 상세는 아직 잇기 전 값이다. 그 값으로 초안을 만들면 안 된다.
    await waitFor(() => expect(detailGets()).toBe(2));
    expect(await screen.findByText(/실시간 연결이 끝나면/)).toBeInTheDocument();
    expect(saveButton()).not.toBeInTheDocument();

    // 뒤 구간에서 실패해도 앞 구간은 이미 바뀌어 있다.
    state.current = after;
    await act(async () => state.link.resolve(badGateway()));

    fireEvent.click(await screen.findByRole("button", { name: "구간 저장" }));
    await screen.findByRole("status");
    expect(state.saved!.legs[1]).toMatchObject({
      id: 21,
      transitLineId: 40,
      boardStopId: 41,
      alightStopId: 42,
    });
  });

  it("does not start from the cached detail when the link finished on another screen", async () => {
    const { state, router } = setup();
    fireEvent.click(await screen.findByRole("button", { name: "실시간 연결" }));
    await act(() => router.navigate("/"));
    state.current = after;
    await act(async () => state.link.resolve(json(result)));

    const hold = deferred<void>();
    state.holdDetail = hold.promise;
    await act(() => router.navigate("/routes/7/edit"));
    expect(await screen.findByRole("heading", { name: detail.route.name })).toBeInTheDocument();
    expect(saveButton()).not.toBeInTheDocument();

    await act(async () => hold.resolve());
    fireEvent.click(await screen.findByRole("button", { name: "구간 저장" }));
    await screen.findByRole("status");
    expect(state.saved!.legs[1]).toMatchObject({ transitLineId: 40, boardStopId: 41 });
  });
});
