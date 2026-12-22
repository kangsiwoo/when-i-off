import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { beforeEach, describe, expect, it } from "vitest";
import type { CommuteRouteDetail, Place, RouteCandidate, RouteCandidates } from "../api/client";
import { setToken } from "../auth/token";
import { route } from "../test/fixtures";
import { json, renderApp } from "../test/render";
import { PLACE_SEARCH_DEBOUNCE_MS } from "./PlaceSearchInput";

beforeEach(() => setToken("devtoken"));

const dongtan: Place = {
  name: "동탄역",
  address: "경기 화성시 오산동 1",
  roadAddress: null,
  category: "교통,수송 > 지하철,전철 > 수도권GTX > GTX-A",
  lat: 37.2003,
  lng: 127.0955,
  kind: "PLACE",
};
const suseo: Place = { ...dongtan, name: "수서역", category: null, lat: 37.4876, lng: 127.1018 };

const walk = (from: [number, number], to: [number, number]) =>
  ({
    legType: "WALK",
    startLat: from[0],
    startLng: from[1],
    endLat: to[0],
    endLng: to[1],
  }) as const;

const gtx: RouteCandidate = {
  index: 0,
  totalTimeSec: 1800,
  totalWalkM: 300,
  transfers: 0,
  fare: 4450,
  summary: "도보 → GTX-A → 도보",
  legs: [
    walk([37.2003, 127.0955], [37.201167, 127.095111]),
    {
      legType: "TRANSIT",
      mode: "GTX",
      line: { name: "GTX-A", stdgCd: "GTX-A", externalId: "L09" },
      boardStop: {
        name: "동탄",
        lat: 37.201167,
        lng: 127.095111,
        stdgCd: "GTX-A",
        externalId: "X111",
      },
      alightStop: {
        name: "수서",
        lat: 37.48694,
        lng: 127.10194,
        stdgCd: "GTX-A",
        externalId: "X108",
      },
      plannedTravelSec: 1200,
      stationCount: 3,
    },
    walk([37.48694, 127.10194], [37.4876, 127.1018]),
  ],
};
const bus: RouteCandidate = {
  ...gtx,
  index: 2,
  totalTimeSec: 4200,
  transfers: 0,
  fare: 2800,
  summary: "도보 → 7000 → 도보",
  legs: [
    walk([37.2003, 127.0955], [37.2009, 127.0961]),
    {
      legType: "TRANSIT",
      mode: "BUS",
      line: { name: "7000", stdgCd: "ODSAY", externalId: "52001", agency: "광역" },
      boardStop: {
        name: "동탄역",
        lat: 37.2009,
        lng: 127.0961,
        stdgCd: "ODSAY",
        externalId: "300101",
      },
      alightStop: {
        name: "수서역",
        lat: 37.4869,
        lng: 127.1021,
        stdgCd: "ODSAY",
        externalId: "300202",
      },
      plannedTravelSec: 1080,
      stationCount: 9,
    },
    walk([37.4869, 127.1021], [37.4876, 127.1018]),
  ],
};
const found: RouteCandidates = { candidates: [gtx, bus], excludedCount: 1 };

type Handler = (req: Request, url: URL) => Response | undefined | Promise<Response | undefined>;

/** 장소 검색은 검색어로, 나머지는 테스트별 handler로. */
function backend(handler: Handler = () => undefined) {
  return async (req: Request) => {
    const url = new URL(req.url);
    const custom = await handler(req, url);
    if (custom) return custom;
    if (req.method === "GET" && url.pathname === "/api/v1/places") {
      const q = url.searchParams.get("query");
      return json(q === "동탄역" ? [dongtan] : q === "수서역" ? [suseo] : []);
    }
    if (req.method === "GET" && url.pathname === "/api/v1/commute-routes") return json([route]);
    throw new Error(`unexpected ${req.method} ${req.url}`);
  };
}

const calls = (fetch: { mock: { calls: [Request][] } }, method: string, path: string) =>
  fetch.mock.calls.filter(([r]) => r.method === method && new URL(r.url).pathname === path);

async function pick(label: "출발" | "도착", query: string) {
  fireEvent.change(await screen.findByLabelText(label), { target: { value: query } });
  const results = await screen.findByRole("list", { name: `${label} 검색 결과` });
  fireEvent.click(within(results).getByRole("button", { name: query }));
}

describe("route plan: from addresses to a route", () => {
  it("searches both places, lists candidates, creates the picked one and opens its detail", async () => {
    let posted: unknown;
    const created: CommuteRouteDetail = {
      route: { ...route, id: 31, name: "버스 출근" },
      legs: [],
    };
    const { fetch, router } = renderApp(
      "/routes/plan",
      backend(async (req, url) => {
        if (url.pathname === "/api/v1/route-planner/candidates") return json(found);
        if (req.method === "POST" && url.pathname === "/api/v1/route-planner/routes") {
          posted = await req.json();
          return json(created, 201);
        }
        if (url.pathname === "/api/v1/commute-routes/31") return json(created);
      }),
    );

    fireEvent.change(await screen.findByLabelText("이름"), { target: { value: " 버스 출근 " } });
    await pick("출발", "동탄역");
    // 고른 장소: 이름·주소·좌표가 보이고 결과 목록은 닫힌다
    expect(await screen.findByText(/37\.20030, 127\.09550/)).toBeInTheDocument();
    expect(screen.queryByRole("list", { name: "출발 검색 결과" })).not.toBeInTheDocument();
    await pick("도착", "수서역");

    fireEvent.click(screen.getByRole("button", { name: "경로 찾기" }));

    const cards = await screen.findByRole("group", { name: "경로 후보" });
    expect(within(cards).getAllByRole("radio")).toHaveLength(2);
    expect(within(cards).getByText("GTX-A (GTX) 동탄 → 수서 · 3정거장 · 20분")).toBeInTheDocument();
    expect(within(cards).getByText("4,450원")).toBeInTheDocument();
    expect(screen.getByText(/경로 1개는/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "www.ODsay.com" })).toBeInTheDocument();
    const candidateRequests = calls(fetch, "GET", "/api/v1/route-planner/candidates");
    expect(candidateRequests).toHaveLength(1);
    expect(Object.fromEntries(new URL(candidateRequests[0]![0].url).searchParams)).toEqual({
      originLat: "37.2003",
      originLng: "127.0955",
      destinationLat: "37.4876",
      destinationLng: "127.1018",
    });

    fireEvent.click(within(cards).getByRole("radio", { name: "도보 → 7000 → 도보" }));
    fireEvent.change(screen.getByLabelText("목표 도착 시각 (KST)"), { target: { value: "08:50" } });
    fireEvent.click(screen.getByRole("button", { name: "이 경로로 만들기" }));

    await waitFor(() => expect(router.state.location.pathname).toBe("/routes/31"));
    expect(posted).toEqual({
      name: "버스 출근",
      direction: "TO_WORK",
      origin: { lat: 37.2003, lng: 127.0955 },
      destination: { lat: 37.4876, lng: 127.1018 },
      isActive: true,
      defaultTargetArrivalTime: "08:50",
      defaultTargetDayTypes: ["WEEKDAY"],
      candidate: { legs: bus.legs },
    });
  });

  it("asks for both places before searching routes and for a candidate before creating", async () => {
    const { fetch } = renderApp("/routes/plan", backend());

    fireEvent.click(await screen.findByRole("button", { name: "경로 찾기" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("출발과 도착을 검색해서 고르세요.");

    fireEvent.change(screen.getByLabelText("이름"), { target: { value: "x" } });
    fireEvent.click(screen.getByRole("button", { name: "이 경로로 만들기" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("경로를 찾아 후보 하나를 고르세요.");
    expect(calls(fetch, "GET", "/api/v1/route-planner/candidates")).toHaveLength(0);
    expect(calls(fetch, "POST", "/api/v1/route-planner/routes")).toHaveLength(0);
  });

  it("typing again after picking clears the picked place and the candidates", async () => {
    renderApp(
      "/routes/plan",
      backend((_req, url) =>
        url.pathname === "/api/v1/route-planner/candidates" ? json(found) : undefined,
      ),
    );
    await pick("출발", "동탄역");
    await pick("도착", "수서역");
    fireEvent.click(screen.getByRole("button", { name: "경로 찾기" }));
    expect(await screen.findByRole("group", { name: "경로 후보" })).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText("출발"), { target: { value: "동탄" } });

    expect(screen.queryByRole("group", { name: "경로 후보" })).not.toBeInTheDocument();
    expect(await screen.findByText("“동탄” 검색 결과가 없습니다.")).toBeInTheDocument();
  });
});

describe("route plan: Enter in the place search box (#120)", () => {
  it("searches at once instead of submitting the route form", async () => {
    const { fetch } = renderApp("/routes/plan", backend());
    const input = await screen.findByLabelText("출발");
    fireEvent.change(input, { target: { value: "시험역" } });

    // 기본 동작(폼 제출)을 막으면 fireEvent가 false를 돌려준다. jsdom은 Enter로 폼을 제출하지 않는다.
    expect(fireEvent.keyDown(input, { key: "Enter" })).toBe(false);
    await waitFor(() => expect(calls(fetch, "GET", "/api/v1/places")).toHaveLength(1), {
      timeout: PLACE_SEARCH_DEBOUNCE_MS - 100,
    });

    // 디바운스가 끝나도 같은 검색어를 한 번 더 부르지 않는다.
    await new Promise((r) => setTimeout(r, PLACE_SEARCH_DEBOUNCE_MS + 50));
    expect(calls(fetch, "GET", "/api/v1/places")).toHaveLength(1);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("leaves the Enter that finishes a Korean composition alone", async () => {
    const { fetch } = renderApp("/routes/plan", backend());
    const input = await screen.findByLabelText("출발");
    fireEvent.change(input, { target: { value: "시험여" } });

    expect(fireEvent.keyDown(input, { key: "Enter", isComposing: true })).toBe(true);
    // Safari는 조합이 끝난 뒤에 keydown을 보낸다: isComposing은 false, keyCode만 229다.
    expect(fireEvent.keyDown(input, { key: "Enter", keyCode: 229 })).toBe(true);
    expect(calls(fetch, "GET", "/api/v1/places")).toHaveLength(0);
  });
});

describe("route plan: quota and errors", () => {
  it("says the Kakao key is missing on 503 and does not retry", async () => {
    const { fetch } = renderApp(
      "/routes/plan",
      backend((_req, url) =>
        url.pathname === "/api/v1/places"
          ? json(
              {
                title: "Service Unavailable",
                status: 503,
                detail: "…",
                missingKey: "KAKAO_REST_API_KEY",
              },
              503,
            )
          : undefined,
      ),
    );

    fireEvent.change(await screen.findByLabelText("출발"), { target: { value: "동탄역" } });

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "주소 검색을 쓸 수 없습니다. 서버에 카카오 REST API 키(KAKAO_REST_API_KEY)가 설정되지 않았습니다.",
    );
    expect(calls(fetch, "GET", "/api/v1/places")).toHaveLength(1);
  });

  it("shows the no-route detail from the server as is", async () => {
    renderApp(
      "/routes/plan",
      backend((_req, url) =>
        url.pathname === "/api/v1/route-planner/candidates"
          ? json(
              {
                title: "Unprocessable Entity",
                status: 422,
                detail:
                  "출발지와 도착지가 700m 안이라 대중교통 경로가 없습니다. 걸어서 가는 경로는 직접 등록하세요.",
                odsayErrorCode: "-98",
              },
              422,
            )
          : undefined,
      ),
    );
    await pick("출발", "동탄역");
    await pick("도착", "수서역");
    fireEvent.click(screen.getByRole("button", { name: "경로 찾기" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "출발지와 도착지가 700m 안이라 대중교통 경로가 없습니다.",
    );
  });

  it("does not search the same places twice, but retries after a failure only when asked", async () => {
    let fail = true;
    const { fetch } = renderApp(
      "/routes/plan",
      backend((_req, url) => {
        if (url.pathname !== "/api/v1/route-planner/candidates") return undefined;
        return fail
          ? json(
              {
                title: "Bad Gateway",
                status: 502,
                detail: "ODsay 경로 검색이 실패했습니다: ODsay 500",
              },
              502,
            )
          : json(found);
      }),
    );
    await pick("출발", "동탄역");
    await pick("도착", "수서역");
    const candidateCalls = () => calls(fetch, "GET", "/api/v1/route-planner/candidates").length;

    fireEvent.click(screen.getByRole("button", { name: "경로 찾기" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("ODsay 경로 검색이 실패했습니다");
    // 5xx여도 자동으로 다시 부르지 않는다 (일 30회)
    expect(candidateCalls()).toBe(1);

    fail = false;
    fireEvent.click(screen.getByRole("button", { name: "경로 찾기" }));
    expect(await screen.findByRole("group", { name: "경로 후보" })).toBeInTheDocument();
    expect(candidateCalls()).toBe(2);

    // 받은 결과가 있으면 같은 출발·도착으로는 다시 부르지 않는다
    fireEvent.click(screen.getByRole("button", { name: "경로 찾기" }));
    expect(candidateCalls()).toBe(2);
  });
});

describe("route plan: entry points", () => {
  it("tells where buses are connected to realtime: the route detail, not the leg editor", async () => {
    renderApp("/routes/plan", backend());

    expect(await screen.findByText(/경로 상세의 “실시간 연결”/)).toBeInTheDocument();
  });

  it("the route list links to the address flow", async () => {
    const { router } = renderApp("/", backend());

    fireEvent.click(await screen.findByRole("link", { name: "주소로 경로 만들기" }));

    await waitFor(() => expect(router.state.location.pathname).toBe("/routes/plan"));
    expect(await screen.findByRole("heading", { name: "주소로 경로 만들기" })).toBeInTheDocument();
  });

  it("the map-based create page links to it too", async () => {
    renderApp("/routes/new", backend());

    expect(await screen.findByRole("link", { name: "주소로 경로 만들기" })).toHaveAttribute(
      "href",
      "/routes/plan",
    );
  });
});
