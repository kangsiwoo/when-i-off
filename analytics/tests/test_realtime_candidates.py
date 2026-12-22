"""실시간 후보와 시간표를 합치는 규칙, 폴링 기록 읽기, recommend 조립 (#117). DB는 가짜다."""

from __future__ import annotations

from collections.abc import Sequence
from datetime import datetime, timedelta
from typing import Any, Self, cast

import pytest

from conftest import kst
from whenioff_analytics import service
from whenioff_analytics.daytype import DayType
from whenioff_analytics.io.arrivals import (
    REALTIME_MAX_AGE,
    SOURCE,
    RealtimeSnapshot,
    load_polls,
    load_realtime_snapshot,
)
from whenioff_analytics.io.db import Connection
from whenioff_analytics.io.routes import CommuteRoute, RouteLeg
from whenioff_analytics.io.schedules import ScheduledDeparture
from whenioff_analytics.model.arrivals import SeenVehicle
from whenioff_analytics.model.candidates import timetable_outside_realtime
from whenioff_analytics.model.lead_time import LeadTimeCalibration
from whenioff_analytics.model.lookup import Provenance
from whenioff_analytics.service import RealtimeVehicleOutOfReachError, compute_recommendation


def hm(raw: str) -> datetime:
    return kst(f"2026-09-22 {raw}")


# ---------------------------------------------------------------------------
# 시간표와 합치기
# ---------------------------------------------------------------------------

TIMETABLE = [hm(t) for t in ("06:30", "07:00", "07:30", "08:00", "08:30")]


def test_realtime_replaces_the_timetable_only_as_far_as_it_sees() -> None:
    # 07:05에 본 목록의 마지막 차가 07:33. 07:30은 그 차의 자리라 빠지고, 이미 떠난 차와 뒤차는 남는다.
    kept = timetable_outside_realtime(TIMETABLE, hm("07:05"), [hm("07:08"), hm("07:33")])
    assert kept == [hm("06:30"), hm("07:00"), hm("08:00"), hm("08:30")]


def test_an_early_vehicle_does_not_leave_its_timetable_slot_behind() -> None:
    kept = timetable_outside_realtime(TIMETABLE, hm("07:05"), [hm("07:26")])
    assert hm("07:30") not in kept


def test_a_vehicle_far_from_any_slot_removes_none_beyond_it() -> None:
    kept = timetable_outside_realtime([hm("08:00")], hm("07:05"), [hm("07:20")])
    assert kept == [hm("08:00")]


def test_without_predictions_the_timetable_is_untouched() -> None:
    assert timetable_outside_realtime(TIMETABLE, hm("07:05"), []) == TIMETABLE
    assert timetable_outside_realtime([], hm("07:05"), [hm("07:20")]) == []


# ---------------------------------------------------------------------------
# 읽기
# ---------------------------------------------------------------------------


class FakeCursor:
    def __init__(self, rows: Sequence[tuple[Any, ...]], asked: list[dict[str, Any]]) -> None:
        self._rows = rows
        self._asked = asked

    def __enter__(self) -> Self:
        return self

    def __exit__(self, *exc: object) -> None:
        return None

    def execute(self, sql: str, params: dict[str, Any]) -> None:
        self._asked.append(params)

    def fetchall(self) -> Sequence[tuple[Any, ...]]:
        return self._rows


class FakeConnection:
    def __init__(self, *rows: tuple[Any, ...]) -> None:
        self._rows = rows
        self.asked: list[dict[str, Any]] = []

    def cursor(self) -> FakeCursor:
        return FakeCursor(self._rows, self.asked)


def test_polls_without_vehicles_are_kept_and_pairs_are_separate() -> None:
    conn = FakeConnection(
        (7, 100, hm("07:00"), 2, hm("07:03")),
        (7, 100, hm("07:00"), None, hm("07:30")),
        (7, 100, hm("07:01"), None, None),  # 차가 0대인 조회 (LEFT JOIN의 빈 줄)
        (8, 100, hm("07:01"), 1, hm("07:02")),
    )
    polls = load_polls(cast(Connection, conn))
    assert [(p.polled_at, p.vehicles) for p in polls[(7, 100)]] == [
        (hm("07:00"), (SeenVehicle(2, hm("07:03")), SeenVehicle(None, hm("07:30")))),
        (hm("07:01"), ()),
    ]
    assert len(polls[(8, 100)]) == 1
    assert conn.asked == [{"source": SOURCE, "since": None}]


def test_snapshot_looks_back_only_as_far_as_a_fresh_poll() -> None:
    conn = FakeConnection((hm("07:00"), hm("07:03")), (hm("07:00"), hm("07:30")))
    snapshot = load_realtime_snapshot(cast(Connection, conn), 7, 100, hm("07:01"))
    assert snapshot == RealtimeSnapshot(hm("07:00"), (hm("07:03"), hm("07:30")))
    assert conn.asked[0]["oldest"] == hm("07:01") - REALTIME_MAX_AGE
    assert load_realtime_snapshot(cast(Connection, FakeConnection()), 7, 100, hm("07:01")) is None


# ---------------------------------------------------------------------------
# recommend 조립: 버스 한 구간, 승차 정류장까지 도보 0초
# ---------------------------------------------------------------------------

LINE, BOARD, ALIGHT = 7, 100, 200
TARGET = hm("09:00")
OBSERVED = hm("07:40")
# 차내 20분(σ 3분)이라 08:30까지 오는 차만 09:00에 맞는다.
LEG = RouteLeg(
    id=1,
    seq_order=1,
    leg_type="TRANSIT",
    start_lat=None,
    start_lng=None,
    end_lat=None,
    end_lng=None,
    planned_distance_m=None,
    transit_line_id=LINE,
    transit_line_name="버스",
    board_stop_id=BOARD,
    board_stop_name="승차",
    alight_stop_id=ALIGHT,
    alight_stop_name="하차",
    planned_travel_sec=1200,
    crossings=(),
)
LEAD_ROWS = [
    LeadTimeCalibration(LINE, BOARD, 240, 480, 10, 40, 12),
    LeadTimeCalibration(LINE, BOARD, 900, 1500, -60, 170, 9),
    LeadTimeCalibration(LINE, BOARD, 1500, 2400, -30, 250, 3),
]


@pytest.fixture
def world(monkeypatch: pytest.MonkeyPatch) -> dict[str, Any]:
    state: dict[str, Any] = {"timetable": [], "snapshot": None}

    def departures(*_args: object) -> tuple[ScheduledDeparture, ...]:
        return tuple(
            ScheduledDeparture(d.date(), DayType.WEEKDAY, d.timetz().replace(tzinfo=None), d)
            for d in state["timetable"]
        )

    monkeypatch.setattr(service, "load_route", lambda _c, route_id: CommuteRoute(route_id, 1, "출근", (LEG,)))
    monkeypatch.setattr(service, "load_signal_cycles", lambda *_a: {})
    monkeypatch.setattr(service, "load_walking_profiles_for_user", lambda *_a: [])
    monkeypatch.setattr(service, "resolve_leg_direction", lambda *_a: "UP")
    monkeypatch.setattr(service, "load_scheduled_departures", departures)
    monkeypatch.setattr(service, "load_realtime_snapshot", lambda *_a: state["snapshot"])
    monkeypatch.setattr(service, "load_prediction_rows", lambda *_a: [])
    monkeypatch.setattr(service, "load_travel_time_rows", lambda *_a: [])
    monkeypatch.setattr(service, "load_lead_time_rows", lambda *_a: LEAD_ROWS)
    return state


def recommend(now: datetime = OBSERVED) -> service.RecommendationResult:
    return compute_recommendation(cast(Connection, object()), 1, TARGET, now=now)


def test_a_bus_without_a_timetable_is_recommended_from_the_realtime_list(world: dict[str, Any]) -> None:
    world["snapshot"] = RealtimeSnapshot(OBSERVED, (hm("07:46"), hm("08:02")))
    result = recommend()
    (chosen,) = result.recommendation.chosen
    used = result.candidate_inputs(1, chosen.candidate)
    # 22분 앞선 예측이므로 900~1500초 구간의 보정: 평균 1분 일찍, σ 170초 → 5% 분위수까지 가 있는다.
    assert used.prediction_error.provenance is Provenance.LEAD_TIME
    assert (used.lead_sec, used.prediction_error.sample_count) == (22 * 60, 9)
    assert chosen.candidate.board.mean_at == hm("08:01")
    early = (hm("08:01") - chosen.be_at_stop_by).total_seconds()
    assert early == pytest.approx(1.645 * 170, abs=1)


def test_a_thin_band_uses_the_nearer_one_and_timetable_vehicles_the_default(world: dict[str, Any]) -> None:
    world["snapshot"] = RealtimeSnapshot(OBSERVED, (hm("07:46"), hm("08:12")))
    result = recommend()
    used = result.candidate_inputs(1, result.recommendation.chosen[0].candidate)
    assert used.lead_sec == 32 * 60  # 1500~2400초 구간은 3대뿐이라 900~1500초의 σ를 쓴다
    assert (used.prediction_error.value.stddev, used.prediction_error.sample_count) == (170.0, 9)

    # 아직 목록에 없는 08:25 시간표 차가 더 늦게 나가도 되는 답이다.
    world["timetable"] = [hm("07:45"), hm("08:10"), hm("08:25")]
    later = recommend()
    chosen = later.recommendation.chosen[0].candidate
    assert chosen.board.mean_at == hm("08:25")
    assert later.candidate_inputs(1, chosen).lead_sec is None
    assert later.candidate_inputs(1, chosen).prediction_error.provenance is Provenance.DEFAULT
    scheduled = [c.candidate.board.mean_at for c in later.inputs[0].candidates if c.lead_sec is None]
    assert scheduled == [hm("08:25")]  # 07:45와 08:10은 실시간으로 보이는 두 차다


def test_vehicles_after_the_target_are_not_candidates(world: dict[str, Any]) -> None:
    world["snapshot"] = RealtimeSnapshot(OBSERVED, (TARGET + timedelta(seconds=1),))
    with pytest.raises(service.NoCandidateVehiclesError, match="scheduled or realtime"):
        recommend()


def test_a_realtime_vehicle_already_out_of_reach_is_not_recommended(world: dict[str, Any]) -> None:
    """2분 뒤 떠날 차만 보인다. "벌써 나갔어야 한다"를 새 추천으로 쓰면 뒤차로 충분한 사람을 재촉한다."""
    world["snapshot"] = RealtimeSnapshot(OBSERVED, (hm("07:42"),))
    with pytest.raises(RealtimeVehicleOutOfReachError):
        recommend()
    # 시간표 차는 예전 그대로다: 지난 뒤 다시 계산해도 같은 추천이 나온다.
    world["snapshot"] = None
    world["timetable"] = [hm("07:42")]
    assert recommend(now=hm("08:50")).recommendation.leave_home_at < hm("07:42")


def test_realtime_label_is_a_kst_wall_clock(world: dict[str, Any]) -> None:
    world["snapshot"] = RealtimeSnapshot(OBSERVED, (hm("07:46"),))
    (candidate,) = recommend().inputs[0].candidates
    assert candidate.candidate.label == "2026-09-22 07:46:00 KST (realtime, 6 min ahead)"
