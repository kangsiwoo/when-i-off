"""남은 시간 구간별 예측 오차와 recommend의 조회 (#117). 모두 합성 데이터다."""

from __future__ import annotations

from datetime import date, datetime, time, timedelta

import pytest

from conftest import kst
from whenioff_analytics import defaults
from whenioff_analytics.daytype import DayType
from whenioff_analytics.model.arrivals import InferredArrival, Sighting
from whenioff_analytics.model.arrivals import SeenVehicle as Vehicle
from whenioff_analytics.model.calibration import (
    PREDICTION_STDDEV_FLOOR_SEC,
    BandKey,
    PredictionCalibration,
)
from whenioff_analytics.model.distributions import Normal
from whenioff_analytics.model.lead_time import (
    LEAD_BAND_EDGES_SEC,
    LeadSample,
    LeadTimeCalibration,
    lead_band_of,
    lead_samples,
    lead_time_calibrations,
)
from whenioff_analytics.model.lookup import (
    MIN_CALIBRATION_SAMPLES,
    Provenance,
    min_sample_count,
    resolve_candidate,
    resolve_lead_time,
)

LINE, STOP = 7, 100
T0 = kst("2026-09-22 08:00")
NO_HOLIDAYS: frozenset[date] = frozenset()
PLANNED = 1200.0


def arrival(at: datetime, *predictions: tuple[float, float]) -> InferredArrival:
    """`predictions`는 (도착 몇 초 전의 조회, 그 예측의 오차 = 실제 − 예측)."""
    track = tuple(
        Sighting(at - timedelta(seconds=before), Vehicle(1, at - timedelta(seconds=error)))
        for before, error in sorted(predictions, reverse=True)
    )
    return InferredArrival(track, at, at + timedelta(seconds=30), 1)


def sample(error: float, band: tuple[int, int] = (240, 480), day: int = 0) -> LeadSample:
    return LeadSample(LINE, STOP, band, T0 + timedelta(days=day), 1, error)


def row(
    count: int, band: tuple[int, int] = (240, 480), bias: int = 20, sigma: int = 40
) -> LeadTimeCalibration:
    return LeadTimeCalibration(LINE, STOP, *band, bias, sigma, count)


# ---------------------------------------------------------------------------
# 표본
# ---------------------------------------------------------------------------


def test_bands_are_half_open_and_end_at_the_last_edge() -> None:
    assert lead_band_of(0) == (0, 60)
    assert lead_band_of(59.9) == (0, 60)
    assert lead_band_of(60) == (60, 120)
    assert lead_band_of(LEAD_BAND_EDGES_SEC[-1]) is None
    assert lead_band_of(-1) is None  # 예정 시각이 이미 지난 예측


def test_a_vehicle_gives_one_sample_per_band_from_its_middle_observation() -> None:
    # 240~480초 구간에 관측 셋, 60~120초 구간에 하나. 구간은 예측 기준의 남은 시간(= 실제 − 오차)이다.
    found = lead_samples(LINE, STOP, [arrival(T0, (450, 10), (390, 50), (330, 90), (100, -5))])
    assert [(s.band, s.error_sec) for s in found] == [((60, 120), -5.0), ((240, 480), 50.0)]


def test_the_error_is_actual_minus_predicted() -> None:
    late = lead_samples(LINE, STOP, [arrival(T0, (300, 45))])
    assert late[0].error_sec == 45.0  # 예측보다 45초 늦게 왔다


def test_sample_count_counts_vehicles_not_observations() -> None:
    long_seen = arrival(T0, *((float(before), 0.0) for before in range(245, 475, 5)))
    (only,) = lead_time_calibrations(lead_samples(LINE, STOP, [long_seen]))
    assert only.sample_count == 1
    assert only.stddev_sec == defaults.PREDICTION_STDDEV_SEC  # 표본 1개의 σ는 콜드스타트 값


def test_calibration_groups_by_line_stop_and_band() -> None:
    other_stop = LeadSample(LINE, STOP + 1, (240, 480), T0, 1, 500.0)
    rows = lead_time_calibrations([sample(10), sample(30), sample(-200, (900, 1500)), other_stop])
    assert [(r.stop_id, r.lead_start_sec, r.lead_end_sec, r.bias_sec, r.sample_count) for r in rows] == [
        (STOP, 240, 480, 20, 2),
        (STOP, 900, 1500, -200, 1),
        (STOP + 1, 240, 480, 500, 1),
    ]


def test_identical_errors_keep_the_stddev_floor() -> None:
    (only,) = lead_time_calibrations([sample(12, day=d) for d in range(6)])
    assert (only.bias_sec, only.stddev_sec) == (12, PREDICTION_STDDEV_FLOOR_SEC)


# ---------------------------------------------------------------------------
# recommend의 조회
# ---------------------------------------------------------------------------


def test_lead_band_is_used_from_the_minimum_number_of_vehicles() -> None:
    enough = resolve_lead_time([row(MIN_CALIBRATION_SAMPLES)], 300)
    assert enough is not None
    assert (enough.value, enough.provenance, enough.sample_count) == (
        Normal(20.0, 40.0),
        Provenance.LEAD_TIME,
        MIN_CALIBRATION_SAMPLES,
    )
    assert resolve_lead_time([row(MIN_CALIBRATION_SAMPLES - 1)], 300) is None


@pytest.mark.parametrize(("lead", "found"), [(239.9, False), (240, True), (479.9, True), (480, False)])
def test_a_narrower_neighbouring_band_is_not_borrowed(lead: float, found: bool) -> None:
    assert (resolve_lead_time([row(50)], lead) is not None) is found


@pytest.mark.parametrize("lead", [1500, 2300, 4000])
def test_a_thin_far_band_is_not_trusted_more_than_the_nearer_one(lead: float) -> None:
    """더 먼 예측이 더 정확할 수는 없다. 기본 σ 90초로 내려가면 가까운 구간(170초)보다 좁아진다."""
    rows = [row(50), row(8, (900, 1500), -60, 170), row(1, (1500, 2400), -228, 90)]
    found = resolve_lead_time(rows, lead)
    assert found is not None
    assert (found.value, found.sample_count) == (Normal(-60.0, 170.0), 8)
    # 다음 단계(탄 기록)의 σ가 이미 더 넓으면 그쪽을 쓴다.
    assert resolve_lead_time(rows, lead, next_stddev_sec=200.0) is None


WEEKDAY_0800 = BandKey(DayType.WEEKDAY, time(8, 0), time(8, 30))
BOARDED = [PredictionCalibration(LINE, STOP, WEEKDAY_0800, 70, 25, 9)]


def test_realtime_candidate_prefers_its_lead_band_over_boarding_samples() -> None:
    at = kst("2026-09-22 08:10")
    rows = [row(12), row(8, (900, 1500), -60, 170)]
    near = resolve_candidate(
        "n",
        at,
        BOARDED,
        [],
        PLANNED,
        NO_HOLIDAYS,
        lead_sec=300,
        lead_rows=rows,
    )
    assert near.prediction_error.value == Normal(20.0, 40.0)
    assert near.candidate.board.mean_at == at + timedelta(seconds=20)
    # 같은 차라도 25분 전 예측이면 그 구간의 (더 넓은) 오차를 쓴다.
    far = resolve_candidate(
        "f",
        at,
        BOARDED,
        [],
        PLANNED,
        NO_HOLIDAYS,
        lead_sec=1200,
        lead_rows=rows,
    )
    assert far.prediction_error.value == Normal(-60.0, 170.0)
    # 추천에 싣는 표본 수는 두 입력의 최솟값 규칙 그대로다 (차내 시간이 기본값이라 0).
    assert min_sample_count([near]) == 0


def test_a_thin_lead_band_falls_through_to_the_existing_chain() -> None:
    at = kst("2026-09-22 08:10")
    boarded = resolve_candidate(
        "b", at, BOARDED, [], PLANNED, NO_HOLIDAYS, lead_sec=300, lead_rows=[row(MIN_CALIBRATION_SAMPLES - 1)]
    )
    assert boarded.prediction_error.provenance is Provenance.CALIBRATED
    assert boarded.prediction_error.value == Normal(70.0, 25.0)
    cold = resolve_candidate("c", at, [], [], PLANNED, NO_HOLIDAYS, lead_sec=300, lead_rows=[])
    assert cold.prediction_error.provenance is Provenance.DEFAULT


def test_timetable_candidate_never_uses_lead_bands() -> None:
    at = kst("2026-09-22 08:10")
    scheduled = resolve_candidate("s", at, BOARDED, [], PLANNED, NO_HOLIDAYS, lead_rows=[row(50)])
    assert scheduled.prediction_error.provenance is Provenance.CALIBRATED
    assert scheduled.lead_sec is None
