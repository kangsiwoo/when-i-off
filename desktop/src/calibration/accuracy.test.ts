import { describe, expect, it } from "vitest";
import type { LegArrivalAccuracy } from "../api/client";
import {
  arrivalsByDay,
  biasText,
  collectionState,
  latestUpdate,
  leadLabel,
  maxArrivalErrorSec,
  relativeTime,
} from "./accuracy";

const NOW = "2026-10-01T00:00:00Z";

const base: LegArrivalAccuracy = {
  routeLegId: 21,
  generatedAt: NOW,
  realtime: true,
  pollingIdle: false,
  pollsLast24h: 0,
  recentArrivals: [],
  leadTimeRows: [],
};

const arrival = (arrivedAt: string, beforeSec = 30, afterSec = 30) => ({
  arrivedAt,
  lastSeenAt: new Date(Date.parse(arrivedAt) - beforeSec * 1000).toISOString(),
  goneAt: new Date(Date.parse(arrivedAt) + afterSec * 1000).toISOString(),
});

describe("collectionState", () => {
  it.each([
    ["unlinked", { realtime: false, lastPolledAt: "2026-09-30T23:59:00Z", pollsLast24h: 5 }],
    ["never", {}],
    ["live", { lastPolledAt: "2026-09-30T23:59:00Z", pollsLast24h: 1 }],
    ["live", { lastPolledAt: "2026-09-30T23:50:00Z", pollsLast24h: 1 }],
    ["resting", { lastPolledAt: "2026-09-30T23:49:59Z", pollsLast24h: 1, pollingIdle: true }],
    // 조회할 시간대인데(또는 폴링이 꺼져서) 끊긴 것은 쉬는 것이 아니다.
    ["stopped", { lastPolledAt: "2026-09-30T23:49:59Z", pollsLast24h: 1, pollingIdle: false }],
    ["stopped", { lastPolledAt: "2026-09-29T23:00:00Z", pollsLast24h: 0, pollingIdle: true }],
  ] as const)("is %s for %o", (state, over) => {
    expect(collectionState({ ...base, ...over })).toBe(state);
  });
});

describe("relativeTime", () => {
  it.each([
    ["2026-09-30T23:59:01Z", "방금"],
    ["2026-09-30T23:57:10Z", "2분 전"],
    ["2026-09-30T19:00:00Z", "5시간 전"],
    ["2026-09-28T12:00:00Z", "2일 전"],
    // 서버가 응답을 만드는 사이에 끝난 조회. 음수로 보이지 않는다.
    ["2026-10-01T00:00:02Z", "방금"],
  ])("%s → %s", (iso, text) => {
    expect(relativeTime(iso, NOW)).toBe(text);
  });
});

describe("wording", () => {
  it("names the lead-time range in minutes when it is whole minutes", () => {
    expect(leadLabel({ leadStartSec: 0, leadEndSec: 120 })).toBe("0~2분 전");
    expect(leadLabel({ leadStartSec: 600, leadEndSec: 900 })).toBe("10~15분 전");
    expect(leadLabel({ leadStartSec: 90, leadEndSec: 180 })).toBe("1분 30초~3분 전");
  });

  it("says late for a positive bias and early for a negative one", () => {
    expect(biasText(60)).toBe("평균 1분 늦게 옴");
    expect(biasText(-75)).toBe("평균 1분 15초 일찍 옴");
    expect(biasText(0)).toBe("예측대로 옴");
  });
});

describe("latestUpdate", () => {
  it("picks the newest row", () => {
    const row = (updatedAt: string) => ({
      leadStartSec: 0,
      leadEndSec: 60,
      biasSec: 0,
      stddevSec: 30,
      sampleCount: 5,
      updatedAt,
    });
    expect(
      latestUpdate([
        row("2026-09-29T18:00:00Z"),
        row("2026-09-30T18:00:00Z"),
        row("2026-09-28T18:00:00Z"),
      ]),
    ).toBe("2026-09-30T18:00:00Z");
  });
});

describe("arrivals", () => {
  it("groups by KST day and keeps newest first", () => {
    expect(
      arrivalsByDay([
        arrival("2026-09-30T22:41:10Z"),
        arrival("2026-09-30T15:00:00Z"),
        arrival("2026-09-30T14:59:59Z"),
      ]),
    ).toEqual([
      { date: "2026-10-01", times: ["07:41", "00:00"] },
      { date: "2026-09-30", times: ["23:59"] },
    ]);
  });

  it("reports the widest gap between the arrival and either poll", () => {
    expect(maxArrivalErrorSec([])).toBe(0);
    expect(
      maxArrivalErrorSec([
        arrival("2026-09-30T22:41:10Z"),
        arrival("2026-09-30T22:20:00Z", 90, 91),
      ]),
    ).toBe(91);
  });
});
