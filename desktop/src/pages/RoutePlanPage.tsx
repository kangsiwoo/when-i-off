import { useState, type FormEvent } from "react";
import { Link, useNavigate } from "react-router";
import type { CommuteRoute, Place } from "../api/client";
import { useCreatePlannedRoute, useRouteCandidates, type CandidateQuery } from "../api/queries";
import {
  candidateFacts,
  describeTransitLeg,
  plannerErrorMessage,
  transitLegs,
} from "../planner/planner";
import { DEFAULT_TARGET, targetCreateFields, validateTarget } from "../target/defaultTarget";
import { PlaceSearchInput } from "./PlaceSearchInput";
import { SaveStatus } from "./Status";
import { TargetFields } from "./TargetFields";

/**
 * 주소로 경로 만들기 (#105). 출발·도착을 주소나 장소 이름으로 고르고 "경로 찾기"로 대중교통 후보(ODsay)를 받는다.
 * 후보 하나를 고르면 경로와 그 구간·노선·정류장이 한 번에 만들어지고 경로 상세로 간다.
 * 후보 검색은 ODsay 무료 한도(하루 30회)를 쓰므로 버튼을 눌렀을 때만 부른다.
 */
export function RoutePlanPage() {
  const navigate = useNavigate();
  const create = useCreatePlannedRoute();
  const [name, setName] = useState("");
  const [direction, setDirection] = useState<CommuteRoute["direction"]>("TO_WORK");
  const [origin, setOrigin] = useState<Place | null>(null);
  const [destination, setDestination] = useState<Place | null>(null);
  const [defaultTarget, setDefaultTarget] = useState(DEFAULT_TARGET);
  const [query, setQuery] = useState<CandidateQuery | null>(null);
  const [chosen, setChosen] = useState<number | null>(null);
  const [problem, setProblem] = useState<string | null>(null);
  const candidates = useRouteCandidates(query);

  // 출발·도착을 바꾸면 이전 후보는 맞지 않으므로 지운다.
  const changePlace = (set: (p: Place | null) => void) => (p: Place | null) => {
    set(p);
    setQuery(null);
    setChosen(null);
  };

  const findRoutes = () => {
    if (!origin || !destination) return setProblem("출발과 도착을 검색해서 고르세요.");
    setProblem(null);
    const next: CandidateQuery = {
      originLat: origin.lat,
      originLng: origin.lng,
      destinationLat: destination.lat,
      destinationLng: destination.lng,
    };
    const same =
      query != null &&
      (Object.keys(next) as (keyof CandidateQuery)[]).every((k) => query[k] === next[k]);
    // 같은 출발·도착: 받은 후보는 그대로 두고(한도 절약), 실패했을 때만 다시 부른다.
    if (same) {
      if (candidates.isError) void candidates.refetch();
      return;
    }
    setChosen(null);
    setQuery(next);
  };

  const list = candidates.data?.candidates ?? [];
  const picked = list.find((c) => c.index === chosen) ?? null;

  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (name.trim() === "") return setProblem("이름을 넣으세요.");
    if (!query || !picked) return setProblem("경로를 찾아 후보 하나를 고르세요.");
    const targetProblem = validateTarget(defaultTarget);
    if (targetProblem) return setProblem(targetProblem);
    setProblem(null);
    create.mutate(
      {
        name: name.trim(),
        direction,
        origin: { lat: query.originLat, lng: query.originLng },
        destination: { lat: query.destinationLat, lng: query.destinationLng },
        isActive: true,
        ...targetCreateFields(defaultTarget),
        candidate: { legs: picked.legs },
      },
      { onSuccess: (detail) => void navigate(`/routes/${detail.route.id}`) },
    );
  };

  return (
    <section>
      <p>
        <Link to="/">← 경로 목록</Link>
      </p>
      <h1>주소로 경로 만들기</h1>
      <form className="card form route-plan" onSubmit={submit} aria-label="주소로 경로 만들기">
        <div className="field">
          <label htmlFor="plan-name">이름</label>
          <input
            id="plan-name"
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="평일 출근"
          />
        </div>
        <div className="field">
          <label htmlFor="plan-direction">방향</label>
          <select
            id="plan-direction"
            value={direction}
            onChange={(e) => setDirection(e.target.value as CommuteRoute["direction"])}
          >
            <option value="TO_WORK">출근</option>
            <option value="TO_HOME">퇴근</option>
          </select>
        </div>
        <TargetFields idPrefix="plan" value={defaultTarget} onChange={setDefaultTarget} />
        <PlaceSearchInput
          id="plan-origin"
          label="출발"
          value={origin}
          onChange={changePlace(setOrigin)}
          placeholder="주소 또는 장소 (동탄역, 영동대로 513)"
        />
        <PlaceSearchInput
          id="plan-destination"
          label="도착"
          value={destination}
          onChange={changePlace(setDestination)}
          placeholder="주소 또는 장소"
        />
        <div className="plan-find">
          <button
            type="button"
            className="secondary"
            onClick={findRoutes}
            disabled={candidates.isFetching}
          >
            경로 찾기
          </button>
          <span className="muted small">
            ODsay 무료 한도(하루 30회)를 씁니다. 같은 출발·도착은 다시 부르지 않습니다.
          </span>
        </div>

        {candidates.isFetching && <p className="muted">경로를 찾는 중…</p>}
        {candidates.error && (
          <p role="alert" className="error">
            {plannerErrorMessage(candidates.error, "odsay")}
          </p>
        )}
        {candidates.data && (
          <div className="route-candidates">
            {list.length === 0 ? (
              <p className="muted">쓸 수 있는 경로 후보가 없습니다.</p>
            ) : (
              <fieldset>
                <legend>경로 후보</legend>
                <ol className="candidate-cards">
                  {list.map((c) => (
                    <li key={c.index} className="card candidate-card">
                      <label>
                        <input
                          type="radio"
                          name="candidate"
                          checked={chosen === c.index}
                          onChange={() => setChosen(c.index)}
                        />
                        <span className="candidate-summary">{c.summary}</span>
                      </label>
                      <dl className="candidate-facts">
                        {candidateFacts(c).map((f) => (
                          <div key={f.label}>
                            <dt>{f.label}</dt>
                            <dd>{f.value}</dd>
                          </div>
                        ))}
                      </dl>
                      <ul className="candidate-legs small">
                        {transitLegs(c).map((leg, i) => (
                          <li key={i}>{describeTransitLeg(leg)}</li>
                        ))}
                      </ul>
                    </li>
                  ))}
                </ol>
              </fieldset>
            )}
            {candidates.data.excludedCount > 0 && (
              <p className="muted small">
                시외 교통이 섞였거나 정보가 모자란 경로 {candidates.data.excludedCount}개는
                뺐습니다.
              </p>
            )}
            <p className="muted small odsay-credit">
              powered by{" "}
              <a href="https://www.odsay.com" target="_blank" rel="noreferrer">
                www.ODsay.com
              </a>
            </p>
          </div>
        )}

        <button type="submit" disabled={create.isPending}>
          이 경로로 만들기
        </button>
        <SaveStatus problem={problem} error={create.error} saved={false} />
      </form>
      <p className="muted small">
        이렇게 만든 버스·지하철 구간에는 아직 실시간 도착 정보가 연결되지 않습니다. 버스는 만든 뒤
        경로 상세의 “실시간 연결”로 이을 수 있습니다(TAGO가 제공하지 않는 서울 버스는 제외). 구간은
        구간 편집에서 고칩니다.
      </p>
    </section>
  );
}
