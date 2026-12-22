"""쌓인 폴링 기록으로 v2와 v3의 예측 오차 분포를 비교한다 (#117).

v3는 정답과 같은 날의 차로 배우면 점수가 부풀므로 하루씩 빼고 배운다(leave-one-day-out): 그날의 표본은
나머지 날로 만든 보정으로만 채점한다. 비교하는 것은 버스 도착 시각의 분포까지다 — 도보·차내 시간은 두 버전이
같은 값을 쓴다.
"""

from __future__ import annotations

import statistics
from collections import defaultdict
from collections.abc import Callable, Iterable, Sequence
from dataclasses import dataclass
from datetime import date

from whenioff_analytics import defaults
from whenioff_analytics.model.distributions import Normal
from whenioff_analytics.model.lead_time import LeadSample, LeadTimeCalibration, lead_time_calibrations
from whenioff_analytics.model.lookup import resolve_lead_time

V2_ERROR = Normal(mean=defaults.PREDICTION_BIAS_SEC, stddev=defaults.PREDICTION_STDDEV_SEC)
"""직접 탄 기록이 없을 때 v2가 모든 후보에 쓰는 오차. v3도 배운 구간이 없으면 여기로 내려온다."""


@dataclass(frozen=True)
class ScoredSample:
    sample: LeadSample
    v2: Normal
    v3: Normal
    v3_learned: bool
    """v3가 남은 시간 구간(모자라면 더 가까운 구간)의 보정을 썼다. 거짓이면 v2와 같은 값이다."""


@dataclass(frozen=True)
class Score:
    """한 버전의 성적. 표본마다의 분포 `N(bias, σ)`를 실제 오차와 비교한다."""

    mae_sec: float
    """bias를 더한 예측의 평균 절대 오차."""
    coverage: float
    """실제 도착이 [Q(1 − p), Q(p)] 안에 든 비율. p = 0.95면 0.90이 알맞다."""
    width_sec: float
    """그 구간의 평균 폭. 넓기만 해도 coverage는 오르므로 같이 본다."""
    pinball_early_sec: float
    """Q(1 − p)의 pinball loss. recommend가 정류장 도착 시각을 정하는 분위수다."""
    pinball_late_sec: float
    """Q(p)의 pinball loss. recommend가 제때 내리는지 판정하는 분위수다."""

    @property
    def pinball_sec(self) -> float:
        return (self.pinball_early_sec + self.pinball_late_sec) / 2


@dataclass(frozen=True)
class Comparison:
    vehicles: int
    samples: int
    learned: int
    """v3가 배운 값을 쓴 표본 수."""
    mean_error_sec: float
    v2: Score
    v3: Score


def leave_one_day_out(samples: Sequence[LeadSample]) -> list[ScoredSample]:
    scored = []
    for day in sorted({s.service_date for s in samples}):
        rows: dict[tuple[int, int], list[LeadTimeCalibration]] = defaultdict(list)
        for row in lead_time_calibrations(s for s in samples if s.service_date != day):
            rows[(row.transit_line_id, row.stop_id)].append(row)
        for sample in samples:
            if sample.service_date != day:
                continue
            # 표본의 구간 안 어느 lead든 같은 행이라 시작값으로 고른다.
            learned = resolve_lead_time(rows[(sample.transit_line_id, sample.stop_id)], sample.band[0])
            scored.append(
                ScoredSample(
                    sample=sample,
                    v2=V2_ERROR,
                    v3=V2_ERROR if learned is None else learned.value,
                    v3_learned=learned is not None,
                )
            )
    return scored


def pinball_loss(quantile: float, actual: float, p: float) -> float:
    """`p` 분위수 예측의 손실. 작을수록 좋고, 기댓값은 진짜 분위수에서 가장 작다."""
    miss = actual - quantile
    return max(p * miss, (p - 1) * miss)


def compare(scored: Sequence[ScoredSample], p: float = defaults.DEFAULT_PROBABILITY) -> Comparison:
    if not scored:
        raise ValueError("no samples")
    return Comparison(
        vehicles=len({s.sample.vehicle for s in scored}),
        samples=len(scored),
        learned=sum(s.v3_learned for s in scored),
        mean_error_sec=statistics.fmean(s.sample.error_sec for s in scored),
        v2=_score(scored, lambda s: s.v2, p),
        v3=_score(scored, lambda s: s.v3, p),
    )


def _score(scored: Sequence[ScoredSample], pick: Callable[[ScoredSample], Normal], p: float) -> Score:
    pairs = [(s.sample.error_sec, pick(s)) for s in scored]
    bounds = [(actual, model.quantile(1 - p), model.quantile(p)) for actual, model in pairs]
    return Score(
        mae_sec=statistics.fmean(abs(actual - model.mean) for actual, model in pairs),
        coverage=statistics.fmean(low <= actual <= high for actual, low, high in bounds),
        width_sec=statistics.fmean(high - low for _, low, high in bounds),
        pinball_early_sec=statistics.fmean(pinball_loss(low, actual, 1 - p) for actual, low, _ in bounds),
        pinball_late_sec=statistics.fmean(pinball_loss(high, actual, p) for actual, _, high in bounds),
    )


def by_band(scored: Iterable[ScoredSample]) -> list[tuple[tuple[int, int], list[ScoredSample]]]:
    groups: dict[tuple[int, int], list[ScoredSample]] = defaultdict(list)
    for s in scored:
        groups[s.sample.band].append(s)
    return sorted(groups.items())


def by_day(scored: Iterable[ScoredSample]) -> list[tuple[date, list[ScoredSample]]]:
    groups: dict[date, list[ScoredSample]] = defaultdict(list)
    for s in scored:
        groups[s.sample.service_date].append(s)
    return sorted(groups.items())
