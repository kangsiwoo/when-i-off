import { Link } from "react-router";
import type { InferredArrival, LeadTimeCalibrationRow, LegArrivalAccuracy } from "../api/client";
import { useLegArrivalAccuracy } from "../api/queries";
import {
  arrivalsByDay,
  biasText,
  collectionState,
  latestUpdate,
  leadLabel,
  maxArrivalErrorSec,
  relativeTime,
  type CollectionState,
} from "../calibration/accuracy";
import { isLowSample } from "../calibration/chain";
import { formatDuration, formatKst } from "../format";
import { LowBadge } from "./LowBadge";
import { ErrorMessage, Loading } from "./Status";

/**
 * 버스 구간의 도착 수집 상태와 예측 정확도 (#118). 폴링이 살아 있는지, 도착 몇 분 전에 본 예측이 얼마나 틀렸는지,
 * 최근 지나간 차를 보여 준다. 못 받아도 이 칸에만 알리고 같은 화면의 다른 보정값은 그대로 둔다.
 */
export function ArrivalAccuracyPanel({
  routeId,
  legId,
  minSamples,
}: {
  routeId: number;
  legId: number;
  minSamples: number;
}) {
  const query = useLegArrivalAccuracy(routeId, legId);
  const accuracy = query.data;
  return (
    <section aria-label="도착 수집과 예측 정확도">
      <h3>도착 수집</h3>
      {query.isPending ? (
        <Loading />
      ) : accuracy === undefined ? (
        <ErrorMessage error={query.error ?? new Error("no data")} />
      ) : (
        <>
          {query.error && (
            <p role="alert" className="error">
              새로 고침에 실패해 이전 값을 보여 줍니다: {query.error.message}
            </p>
          )}
          <Accuracy accuracy={accuracy} routeId={routeId} minSamples={minSamples} />
        </>
      )}
    </section>
  );
}

function Accuracy({
  accuracy,
  routeId,
  minSamples,
}: {
  accuracy: LegArrivalAccuracy;
  routeId: number;
  minSamples: number;
}) {
  const state = collectionState(accuracy);
  const { leadTimeRows, recentArrivals } = accuracy;
  // 이어지지 않은 버스에 빈 표 두 개를 더 보여 줘도 알려 주는 것이 없다. 예전에 쌓인 기록이 있으면 보여 준다.
  const hasRecords = leadTimeRows.length > 0 || recentArrivals.length > 0;
  return (
    <>
      <CollectionFacts accuracy={accuracy} state={state} />
      <CollectionNote state={state} routeId={routeId} pollsLast24h={accuracy.pollsLast24h} />
      {(state !== "unlinked" || hasRecords) && (
        <>
          <h3>남은 시간별 예측 오차</h3>
          <LeadTimeTable rows={leadTimeRows} minSamples={minSamples} />
          <h3>최근 도착</h3>
          <RecentArrivals arrivals={recentArrivals} />
        </>
      )}
    </>
  );
}

const STATE_BADGE: Record<CollectionState, { label: string; className: string }> = {
  unlinked: { label: "수집 안 함", className: "badge-off" },
  never: { label: "아직 조회 없음", className: "badge-incomplete" },
  live: { label: "수집 중", className: "badge-on" },
  resting: { label: "쉬는 중", className: "badge-off" },
  stopped: { label: "멈춤", className: "badge-incomplete" },
};

function CollectionFacts({
  accuracy,
  state,
}: {
  accuracy: LegArrivalAccuracy;
  state: CollectionState;
}) {
  const badge = STATE_BADGE[state];
  const { lastPolledAt, lastPollVehicleCount, pollsLast24h, generatedAt } = accuracy;
  return (
    <dl className="facts">
      <dt>상태</dt>
      <dd>
        <span className={`badge ${badge.className}`}>{badge.label}</span>
      </dd>
      {lastPolledAt != null && (
        <>
          <dt>마지막 조회</dt>
          <dd>
            {relativeTime(lastPolledAt, generatedAt)}{" "}
            <span className="muted small">
              ({formatKst(lastPolledAt)}) · 그때 오고 있던 차 {lastPollVehicleCount ?? 0}대
            </span>
          </dd>
          <dt>최근 24시간</dt>
          <dd>{pollsLast24h}번 조회</dd>
        </>
      )}
    </dl>
  );
}

function CollectionNote({
  state,
  routeId,
  pollsLast24h,
}: {
  state: CollectionState;
  routeId: number;
  pollsLast24h: number;
}) {
  if (state === "live") return null;
  if (state === "unlinked")
    return (
      <p className="muted small">
        노선이나 승차 정류장이 실시간 도착 정보(TAGO)에 이어지지 않아 도착 기록을 모으지 않습니다.{" "}
        <Link to={`/routes/${routeId}`}>경로 상세</Link>에서 "실시간 연결"을 할 수 있는지, 그 노선이
        서는 정류장을 골랐는지 확인하세요.
      </p>
    );
  if (state === "resting")
    return (
      <p className="muted small">
        정해진 시간대에만 조회하므로 그 밖의 시간에는 쉬는 것이 정상입니다. 시간대는{" "}
        <Link to="/ops">운영</Link>에서 볼 수 있습니다.
      </p>
    );
  return (
    <p className="muted small">
      {state === "never"
        ? "성공한 조회가 아직 한 번도 없습니다."
        : pollsLast24h > 0
          ? "10분 넘게 성공한 조회가 없습니다."
          : "24시간 넘게 성공한 조회가 없습니다."}{" "}
      경로가 사용 중인지, <Link to="/ops">운영</Link>에서 폴링이 켜져 있고 실패하지 않는지
      확인하세요.
    </p>
  );
}

function LeadTimeTable({
  rows,
  minSamples,
}: {
  rows: LeadTimeCalibrationRow[];
  minSamples: number;
}) {
  if (rows.length === 0)
    return (
      <p className="empty">아직 계산한 오차가 없습니다. 지나간 차가 쌓이면 분석 배치가 채웁니다.</p>
    );
  return (
    <>
      <div className="table-scroll">
        <table className="keep-first" aria-label="남은 시간별 예측 오차">
          <thead>
            <tr>
              <th>도착까지</th>
              <th>평균 도착</th>
              <th>흔들림</th>
              <th>지나간 차</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <tr
                key={r.leadStartSec}
                className={isLowSample(r.sampleCount, minSamples) ? "low-sample" : undefined}
              >
                <td>{leadLabel(r)}</td>
                <td>{biasText(r.biasSec)}</td>
                <td>±{formatDuration(r.stddevSec)}</td>
                <td>
                  {r.sampleCount}대 <LowBadge sampleCount={r.sampleCount} minSamples={minSamples} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <p className="muted small">
        도착 몇 분 전에 본 예측이 실제와 얼마나 달랐는지입니다. 흔들림은 표준편차(σ)로, 차 세 대 중
        두 대쯤은 평균에서 이만큼 안에 옵니다. 갱신 {formatKst(latestUpdate(rows))}
      </p>
    </>
  );
}

function RecentArrivals({ arrivals }: { arrivals: InferredArrival[] }) {
  if (arrivals.length === 0)
    return <p className="empty">아직 도착한 것으로 추정한 차가 없습니다.</p>;
  return (
    <>
      <table className="keep-first" aria-label="최근 도착">
        <thead>
          <tr>
            <th>날짜</th>
            <th>도착 시각 (KST, 새것부터)</th>
          </tr>
        </thead>
        <tbody>
          {arrivalsByDay(arrivals).map((day) => (
            <tr key={day.date}>
              <td>{day.date}</td>
              <td>{day.times.join(" · ")}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <p className="muted small">
        조회 목록에서 차가 사라진 때로 추정한 시각이라 실제와 최대{" "}
        {formatDuration(maxArrivalErrorSec(arrivals))} 다를 수 있습니다.
      </p>
    </>
  );
}
