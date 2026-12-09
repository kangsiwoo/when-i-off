import { fireEvent, screen, within } from "@testing-library/react";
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
