import type { InferredArrival, LegArrivalAccuracy, LeadTimeCalibrationRow } from "../api/client";
import { formatDuration } from "../format";
import { formatKstTime, kstDate } from "../kst";

/*
 * 도착 수집과 예측 정확도(#118)의 판단 기준과 문장 — 화면 없는 순수 로직.
 * 시각 차이는 브라우저 시계가 아니라 응답의 `generatedAt`(서버 시각)을 기준으로 센다.
 */

/** 폴링 간격은 1분이다. 몇 번 연달아 실패해도 바로 "쉬는 중"으로 바뀌지 않게 여유를 둔다. */
export const LIVE_WITHIN_SEC = 10 * 60;

/**
 * - `unlinked`: 실시간 노선에 이어지지 않아 조회하지 않는 구간
 * - `never`: 조회할 수 있는데 아직 한 번도 성공하지 않음
 * - `live`: 방금까지 조회함
 * - `resting`: 24시간 안에는 조회했고 지금은 폴링 시간대 밖이라 쉬는 것이 정상
 * - `stopped`: 조회해야 할 때인데(폴링이 꺼진 때 포함) 조회가 끊겼거나, 24시간 넘게 성공한 조회가 없음
 */
export type CollectionState = "unlinked" | "never" | "live" | "resting" | "stopped";

export function secondsSince(iso: string, generatedAt: string): number {
  return Math.max(0, Math.round((Date.parse(generatedAt) - Date.parse(iso)) / 1000));
}

export function collectionState(a: LegArrivalAccuracy): CollectionState {
  if (!a.realtime) return "unlinked";
  if (a.lastPolledAt == null) return "never";
  if (secondsSince(a.lastPolledAt, a.generatedAt) <= LIVE_WITHIN_SEC) return "live";
  return a.pollingIdle && a.pollsLast24h > 0 ? "resting" : "stopped";
}

/** `방금`, `3분 전`, `5시간 전`, `2일 전`. 내림한다. */
export function relativeTime(iso: string, generatedAt: string): string {
  const sec = secondsSince(iso, generatedAt);
  if (sec < 60) return "방금";
  if (sec < 3600) return `${Math.floor(sec / 60)}분 전`;
  if (sec < 86_400) return `${Math.floor(sec / 3600)}시간 전`;
  return `${Math.floor(sec / 86_400)}일 전`;
}

/** 도착까지 남은 시간 구간: `5~10분 전`. 분으로 떨어지지 않으면 `1분 30초~3분 전`. */
export function leadLabel(row: Pick<LeadTimeCalibrationRow, "leadStartSec" | "leadEndSec">) {
  const { leadStartSec: start, leadEndSec: end } = row;
  if (start % 60 === 0 && end % 60 === 0) return `${start / 60}~${end / 60}분 전`;
  return `${formatDuration(start)}~${formatDuration(end)} 전`;
}

/** 실제 − 예측의 평균을 말로: 양수면 늦게, 음수면 일찍 온다. 휴대폰 폭의 표 한 칸에 들어가게 짧게 쓴다. */
export function biasText(biasSec: number): string {
  if (biasSec === 0) return "예측대로";
  return `${formatDuration(Math.abs(biasSec))} ${biasSec > 0 ? "늦게" : "일찍"}`;
}

/** 표 전체의 갱신 시각: 가장 늦게 바뀐 행의 것. 배치는 값이 바뀐 행만 고쳐 쓰므로 행마다 다를 수 있다. */
export function latestUpdate(rows: readonly LeadTimeCalibrationRow[]): string {
  return rows.reduce((latest, r) => {
    return Date.parse(r.updatedAt) > Date.parse(latest) ? r.updatedAt : latest;
  }, rows[0]!.updatedAt);
}

export interface ArrivalDay {
  /** KST 날짜 `yyyy-MM-dd`. */
  date: string;
  /** KST `HH:mm`, 새것부터. */
  times: string[];
}

/** 추정 도착을 KST 날짜별로 묶는다. 받은 순서(새것부터)를 지킨다. */
export function arrivalsByDay(arrivals: readonly InferredArrival[]): ArrivalDay[] {
  const days: ArrivalDay[] = [];
  for (const { arrivedAt } of arrivals) {
    const date = kstDate(arrivedAt);
    const time = formatKstTime(arrivedAt).slice(0, 5);
    const last = days.at(-1);
    if (last?.date === date) last.times.push(time);
    else days.push({ date, times: [time] });
  }
  return days;
}

/** 추정 도착이 실제와 최대 얼마나 다를 수 있나(초): 마지막으로 보인 조회와 안 보인 조회 사이의 어디든 도착일 수 있다. */
export function maxArrivalErrorSec(arrivals: readonly InferredArrival[]): number {
  return arrivals.reduce((max, a) => {
    const at = Date.parse(a.arrivedAt);
    return Math.max(
      max,
      Math.round((at - Date.parse(a.lastSeenAt)) / 1000),
      Math.round((Date.parse(a.goneAt) - at) / 1000),
    );
  }, 0);
}
