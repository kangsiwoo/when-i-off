import { describe, expect, it } from "vitest";
import { ApiError, type Place, type RouteCandidate } from "../api/client";
import {
  candidateFacts,
  describeTransitLeg,
  placeDetail,
  plannerErrorMessage,
  transitLegs,
} from "./planner";

const place = (over: Partial<Place> = {}): Place => ({
  name: "카카오프렌즈 코엑스점",
  address: "서울 강남구 삼성동 159",
  roadAddress: "서울 강남구 영동대로 513",
  category: "가정,생활 > 문구,사무용품 > 디자인문구 > 카카오프렌즈",
  lat: 37.512,
  lng: 127.059,
  kind: "PLACE",
  ...over,
});

const candidate: RouteCandidate = {
  index: 2,
  totalTimeSec: 1260,
  totalWalkM: 435,
  transfers: 0,
  fare: 2800,
  summary: "도보 → 2000 → 도보",
  legs: [
    { legType: "WALK", startLat: 37.5, startLng: 127.04, endLat: 37.504, endLng: 127.05 },
    {
      legType: "TRANSIT",
      mode: "BUS",
      line: { name: "2000", stdgCd: "ODSAY-P2", externalId: "222000075", agency: "직행좌석" },
      boardStop: { name: "선릉역", lat: 37.504, lng: 127.05, stdgCd: "ODSAY-P2", externalId: "1" },
      alightStop: {
        name: "잠실역",
        lat: 37.515,
        lng: 127.099,
        stdgCd: "ODSAY-P2",
        externalId: "2",
      },
      plannedTravelSec: 900,
      stationCount: 7,
      alternativeLineNames: ["1700", "7007"],
    },
    { legType: "WALK", startLat: 37.515, startLng: 127.099, endLat: 37.51, endLng: 127.1 },
  ],
};

describe("placeDetail", () => {
  it("prefers the road address and appends the last category step", () => {
    expect(placeDetail(place())).toBe("서울 강남구 영동대로 513 · 카카오프렌즈");
  });

  it("falls back to the jibun address and skips text equal to the name", () => {
    expect(
      placeDetail(
        place({
          name: "전북 익산시 망산길 11-17",
          roadAddress: "전북 익산시 망산길 11-17",
          address: "전북 익산시 부송동 100",
          category: null,
          kind: "ADDRESS",
        }),
      ),
    ).toBe("");
    expect(placeDetail(place({ roadAddress: null, category: null }))).toBe(
      "서울 강남구 삼성동 159",
    );
  });
});

describe("plannerErrorMessage", () => {
  it("says which key is missing on 503", () => {
    expect(plannerErrorMessage(new ApiError(503, { detail: "x" }), "kakao")).toContain(
      "KAKAO_REST_API_KEY",
    );
    expect(plannerErrorMessage(new ApiError(503, { detail: "x" }), "odsay")).toContain(
      "ODSAY_API_KEY",
    );
  });

  it("shows the server detail as is for 422 and 502", () => {
    const noRoute = new ApiError(422, {
      detail: "출발지와 도착지가 700m 안이라 대중교통 경로가 없습니다.",
    });
    expect(plannerErrorMessage(noRoute, "odsay")).toBe(
      "출발지와 도착지가 700m 안이라 대중교통 경로가 없습니다.",
    );
    const upstream = new ApiError(502, { detail: "ODsay 경로 검색이 실패했습니다: ODsay 500" });
    expect(plannerErrorMessage(upstream, "odsay")).toBe(
      "ODsay 경로 검색이 실패했습니다: ODsay 500",
    );
  });

  it("prefixes anything else", () => {
    expect(plannerErrorMessage(new Error("Failed to fetch"), "kakao")).toBe(
      "검색하지 못했습니다: Failed to fetch",
    );
  });
});

describe("candidate card", () => {
  it("lists the transit legs with stops, stop count, ride time and shared lines", () => {
    expect(transitLegs(candidate)).toHaveLength(1);
    expect(describeTransitLeg(transitLegs(candidate)[0]!)).toBe(
      "2000 (버스) 선릉역 → 잠실역 · 7정거장 · 15분 (같은 구간: 1700, 7007)",
    );
  });

  it("formats time, walk, transfers and fare", () => {
    expect(candidateFacts(candidate)).toEqual([
      { label: "소요", value: "21분" },
      { label: "도보", value: "435 m" },
      { label: "환승", value: "없음" },
      { label: "요금", value: "2,800원" },
    ]);
    expect(
      candidateFacts({ ...candidate, transfers: 2, fare: null, totalWalkM: null }).slice(1),
    ).toEqual([
      { label: "도보", value: "—" },
      { label: "환승", value: "2회" },
      { label: "요금", value: "—" },
    ]);
  });
});
