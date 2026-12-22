import { ApiError, type Place, type RouteCandidate, type RouteLegDraft } from "../api/client";
import { formatDistance, formatDuration, modeLabel } from "../format";

/** backend `PlannerNamespaces.isPlannerBus`와 같다 — 플래너가 만든(TAGO에 없는) 버스 노선·정류장의 `stdgCd`. */
export const isPlannerBus = (stdgCd: string | null | undefined): boolean =>
  stdgCd != null && /^ODSAY(-P\d{1,4})?$/.test(stdgCd);

/** 주소 검색 결과 한 줄의 보조 설명: 도로명 → 지번 순, 장소면 카테고리 끝 단계를 붙인다. */
export function placeDetail(place: Place): string {
  const address = place.roadAddress ?? place.address ?? "";
  const category = place.category?.split(">").pop()?.trim();
  return [address, category].filter((s) => s && s !== place.name).join(" · ");
}

export type PlannerService = "kakao" | "odsay";

const NOT_CONFIGURED: Record<PlannerService, string> = {
  kakao:
    "주소 검색을 쓸 수 없습니다. 서버에 카카오 REST API 키(KAKAO_REST_API_KEY)가 설정되지 않았습니다.",
  odsay: "경로 찾기를 쓸 수 없습니다. 서버에 ODsay API 키(ODSAY_API_KEY)가 설정되지 않았습니다.",
};

/**
 * 검색 실패를 화면 문장으로. 503(키 없음)은 무엇을 설정해야 하는지, 422(그 두 지점으로는 경로가 없음)와
 * 502(외부 API 오류)는 서버 `detail`을 그대로 보인다 — 서버가 사용자에게 보일 문장으로 만들어 준다.
 */
export function plannerErrorMessage(error: Error, service: PlannerService): string {
  if (error instanceof ApiError) {
    if (error.status === 503) return NOT_CONFIGURED[service];
    if (error.status === 422 || error.status === 502) return error.message;
  }
  return `${service === "kakao" ? "검색하지" : "경로를 찾지"} 못했습니다: ${error.message}`;
}

export const transitLegs = (c: RouteCandidate): RouteLegDraft[] =>
  c.legs.filter((l) => l.legType === "TRANSIT");

/** `341 (버스) 선릉역 → 잠실역 · 9정거장 · 19분` — 후보 카드의 대중교통 구간 한 줄. */
export function describeTransitLeg(leg: RouteLegDraft): string {
  const line = leg.line?.name ?? "?";
  const mode = leg.mode ? ` (${modeLabel(leg.mode)})` : "";
  const stops = `${leg.boardStop?.name ?? "?"} → ${leg.alightStop?.name ?? "?"}`;
  const extra = [
    leg.stationCount != null ? `${leg.stationCount}정거장` : null,
    leg.plannedTravelSec != null ? formatDuration(leg.plannedTravelSec) : null,
  ].filter(Boolean);
  const alternatives = leg.alternativeLineNames?.length
    ? ` (같은 구간: ${leg.alternativeLineNames.join(", ")})`
    : "";
  return [`${line}${mode} ${stops}`, ...extra].join(" · ") + alternatives;
}

/** 후보 카드의 숫자들. 값이 없으면 `—`. */
export function candidateFacts(c: RouteCandidate): { label: string; value: string }[] {
  return [
    { label: "소요", value: formatDuration(c.totalTimeSec) },
    { label: "도보", value: formatDistance(c.totalWalkM) },
    { label: "환승", value: c.transfers === 0 ? "없음" : `${c.transfers}회` },
    { label: "요금", value: c.fare != null ? `${c.fare.toLocaleString("ko-KR")}원` : "—" },
  ];
}
