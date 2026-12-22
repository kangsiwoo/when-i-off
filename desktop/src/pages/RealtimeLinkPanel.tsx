import type { RealtimeLinkLeg, RouteLeg } from "../api/client";
import { useLinkRealtime } from "../api/queries";
import { isPlannerBus } from "../planner/planner";
import { SaveError } from "./Status";

function isPlannerBusLeg(leg: RouteLeg): boolean {
  const line = leg.transitLine;
  return leg.legType === "TRANSIT" && line?.mode === "BUS" && isPlannerBus(line.stdgCd);
}

const STATUS_LABEL: Record<RealtimeLinkLeg["status"], string> = {
  LINKED: "연결함",
  ALREADY_LINKED: "이미 연결됨",
  NOT_PLANNER_LINE: "직접 등록한 노선",
  NOT_COVERED: "TAGO 미제공 지역",
  ROUTE_NOT_FOUND: "노선 없음",
  STOPS_NOT_MATCHED: "정류장 못 찾음",
};

function statusBadge(status: RealtimeLinkLeg["status"]): string {
  if (status === "LINKED" || status === "ALREADY_LINKED") return "badge badge-on";
  if (status === "NOT_PLANNER_LINE") return "badge badge-off";
  return "badge badge-incomplete";
}

/**
 * 플래너 버스 구간을 TAGO 실시간 노선에 잇는 버튼과 구간별 결과 (#107). 플래너 버스 구간이 없고 결과도 없으면
 * 아무것도 그리지 않는다 — 이은 뒤 상세를 다시 받아 구간이 바뀌어도 결과는 남긴다.
 */
export function RealtimeLinkPanel({ routeId, legs }: { routeId: number; legs: RouteLeg[] }) {
  const link = useLinkRealtime(routeId);
  const pending = legs.filter(isPlannerBusLeg).length;
  if (pending === 0 && !link.data && !link.error) return null;

  return (
    <section aria-label="실시간 연결">
      <h2>실시간 연결</h2>
      {pending > 0 && (
        <p>
          버스 {pending}구간이 아직 실시간 도착 정보(TAGO)에 이어지지 않았습니다. 정류장 위치로 TAGO
          노선을 찾아 잇습니다 — 서울 버스는 TAGO가 제공하지 않습니다.{" "}
          <button type="button" onClick={() => link.mutate()} disabled={link.isPending}>
            {link.isPending ? "찾는 중…" : "실시간 연결"}
          </button>
        </p>
      )}
      {link.error && (
        <>
          <SaveError error={link.error} />
          {/* 구간마다 따로 저장되어, 뒤 구간에서 오류가 나도 앞 구간은 이어진 채로 남는다. */}
          <p>
            일부 구간은 이미 이어졌을 수 있습니다. 위 구간 표는 다시 불러온 지금 상태입니다. 다시
            시도하면 남은 구간만 잇습니다.
          </p>
        </>
      )}
      {link.data && (
        <>
          <p role="status">
            {link.data.linked > 0
              ? `${link.data.linked}구간을 이었습니다.`
              : "이은 구간이 없습니다."}
          </p>
          <table>
            <thead>
              <tr>
                <th>순서</th>
                <th>노선</th>
                <th>결과</th>
                <th>내용</th>
              </tr>
            </thead>
            <tbody>
              {link.data.legs.map((leg) => (
                <tr key={leg.legId}>
                  <td>{leg.seqOrder}</td>
                  <td>{leg.lineName}</td>
                  <td>
                    <span className={statusBadge(leg.status)}>{STATUS_LABEL[leg.status]}</span>
                  </td>
                  <td>
                    {leg.message}
                    {leg.boardStop && leg.alightStop && (
                      <span className="muted small">
                        {" "}
                        · {leg.boardStop.name}({leg.boardStop.distanceM}m) → {leg.alightStop.name}(
                        {leg.alightStop.distanceM}m)
                      </span>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
    </section>
  );
}
