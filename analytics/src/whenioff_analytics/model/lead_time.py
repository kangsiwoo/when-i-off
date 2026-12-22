"""예측에서 도착까지 남은 시간(lead)별 예측 오차 (ALGORITHM 5.2절, #117).

30분 전 예측과 2분 전 예측은 오차의 크기가 다르다. 추정 도착(`model/arrivals.py`)을 정답으로, 그 차가 보였던
조회마다의 예측이 얼마나 틀렸는지를 남은 시간 구간별로 모은다. 부호는 다른 보정과 같이 실제 − 예측이다.
"""

from __future__ import annotations

import statistics
from collections import defaultdict
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import date, datetime
from itertools import pairwise

from whenioff_analytics import defaults
from whenioff_analytics.daytype import kst_date_of
from whenioff_analytics.model.arrivals import InferredArrival, Sighting
from whenioff_analytics.model.calibration import (
    PREDICTION_STDDEV_FLOOR_SEC,
    round_half_away,
    stddev_or_default,
)

LEAD_BAND_EDGES_SEC = (0, 60, 120, 240, 480, 900, 1500, 2400, 3600)
"""구간 경계(초). 오차가 남은 시간에 비례해 커지므로 도착에 가까울수록 잘게 나눈다 — 구간마다 σ가 대략 1.5배씩
커지는 간격이다. 차 한 대가 거의 모든 구간을 지나가므로 잘게 나눠도 구간별 차 대수는 크게 줄지 않는다.
한 시간 넘게 남은 예측은 실데이터에 없었고(최대 약 45분) 어느 구간에도 넣지 않는다."""

LEAD_BANDS = tuple(pairwise(LEAD_BAND_EDGES_SEC))


@dataclass(frozen=True)
class LeadSample:
    """차 한 대가 한 구간에서 낸 표본 하나."""

    transit_line_id: int
    stop_id: int
    band: tuple[int, int]
    arrived_at: datetime
    seq: int
    error_sec: float
    """추정 도착 − 예측 도착. + = 예측보다 늦게 왔다."""

    @property
    def vehicle(self) -> tuple[int, int, datetime, int]:
        return self.transit_line_id, self.stop_id, self.arrived_at, self.seq

    @property
    def service_date(self) -> date:
        return kst_date_of(self.arrived_at)


@dataclass(frozen=True)
class LeadTimeCalibration:
    transit_line_id: int
    stop_id: int
    lead_start_sec: int
    lead_end_sec: int
    bias_sec: int
    stddev_sec: int
    sample_count: int
    """관측 수가 아니라 차 대수."""


def lead_band_of(lead_sec: float) -> tuple[int, int] | None:
    return next((band for band in LEAD_BANDS if band[0] <= lead_sec < band[1]), None)


def lead_samples(transit_line_id: int, stop_id: int, arrivals: Iterable[InferredArrival]) -> list[LeadSample]:
    """차마다, 지나온 구간마다 표본 하나.

    한 차의 관측들은 같은 도착을 두고 틀린 것이라 서로 독립이 아니다. 전부 세면 오래 보인 차 한 대가
    `MIN_CALIBRATION_SAMPLES`를 혼자 채운다. 구간 안에서는 시간순 가운데 관측을 쓴다 — recommend가 보는 것도
    평균이 아니라 조회 한 번의 값이고, 구간 끝의 관측은 경계에 치우친다.
    """
    samples = []
    for arrival in arrivals:
        by_band: dict[tuple[int, int], list[Sighting]] = defaultdict(list)
        for sighting in arrival.track:
            band = lead_band_of(sighting.lead_sec)
            if band is not None:
                by_band[band].append(sighting)
        for band, sightings in sorted(by_band.items()):
            middle = sightings[(len(sightings) - 1) // 2]
            error = (arrival.arrived_at - middle.vehicle.predicted_at).total_seconds()
            samples.append(LeadSample(transit_line_id, stop_id, band, arrival.arrived_at, arrival.seq, error))
    return samples


def lead_time_calibrations(samples: Iterable[LeadSample]) -> list[LeadTimeCalibration]:
    """노선 × 정류장 × 남은 시간 구간별 bias·σ. σ 규칙(표본 1개, 하한)은 `prediction_calibrations`와 같다."""
    groups: dict[tuple[int, int, tuple[int, int]], list[float]] = defaultdict(list)
    for s in samples:
        groups[(s.transit_line_id, s.stop_id, s.band)].append(s.error_sec)
    return [
        LeadTimeCalibration(
            transit_line_id=line_id,
            stop_id=stop_id,
            lead_start_sec=band[0],
            lead_end_sec=band[1],
            bias_sec=round_half_away(statistics.fmean(errors)),
            stddev_sec=round_half_away(
                stddev_or_default(errors, defaults.PREDICTION_STDDEV_SEC, PREDICTION_STDDEV_FLOOR_SEC)
            ),
            sample_count=len(errors),
        )
        for (line_id, stop_id, band), errors in sorted(groups.items())
    ]
