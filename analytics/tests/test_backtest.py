"""v2·v3 비교의 채점과 leave-one-day-out (#117)."""

from __future__ import annotations

import random
from datetime import timedelta

import pytest

from conftest import kst
from whenioff_analytics.model.backtest import (
    V2_ERROR,
    ScoredSample,
    by_band,
    by_day,
    compare,
    leave_one_day_out,
    pinball_loss,
)
from whenioff_analytics.model.distributions import Normal
from whenioff_analytics.model.lead_time import LeadSample

T0 = kst("2026-09-22 08:00")


def sample(day: int, error: float, band: tuple[int, int] = (240, 480), minute: int = 0) -> LeadSample:
    return LeadSample(7, 100, band, T0 + timedelta(days=day, minutes=minute), 1, error)


def test_pinball_loss_charges_each_side_by_its_weight() -> None:
    assert pinball_loss(100, 110, 0.95) == pytest.approx(9.5)  # 분위수보다 늦게 왔다
    assert pinball_loss(100, 90, 0.95) == pytest.approx(0.5)
    assert pinball_loss(100, 90, 0.05) == pytest.approx(9.5)  # 하위 분위수보다 일찍 왔다 = 차를 놓친다
    assert pinball_loss(100, 100, 0.05) == 0


def test_a_day_is_scored_only_with_the_other_days() -> None:
    """하루만 400초 늦고 나머지 닷새는 0초다. 그날의 채점에 그날의 표본이 새면 bias가 0이 아니다."""
    scored = leave_one_day_out([sample(d, 0.0) for d in range(5)] + [sample(5, 400.0)])
    odd = next(s for s in scored if s.sample.error_sec == 400.0)
    assert odd.v3_learned
    assert odd.v3 == Normal(0.0, 15.0)
    # 나머지 날은 표본이 5개(4 + 튀는 하루)라 배우되, 튀는 날이 섞여 넓다.
    other = next(s for s in scored if s.sample.error_sec == 0.0)
    assert other.v3.mean == 80.0


def test_too_few_vehicles_on_the_other_days_score_as_v2() -> None:
    # 전체로는 5대지만 하루를 빼면 4대뿐이다.
    scored = leave_one_day_out([sample(d, 10.0) for d in range(5)])
    assert all(s.v3 == V2_ERROR and not s.v3_learned for s in scored)
    result = compare(scored)
    assert result.v2 == result.v3
    assert (result.vehicles, result.samples, result.learned) == (5, 5, 0)


def test_scores_of_a_known_distribution() -> None:
    errors = [-200.0, -50.0, 50.0, 200.0]
    scored = [ScoredSample(sample(i, e), V2_ERROR, Normal(0.0, 200.0), True) for i, e in enumerate(errors)]
    result = compare(scored)
    assert result.mean_error_sec == 0
    assert result.v2.mae_sec == 125.0
    assert result.v2.coverage == 0.5  # ±148초
    assert result.v3.coverage == 1.0  # ±329초
    assert result.v3.width_sec > result.v2.width_sec


def test_v3_wins_when_errors_grow_with_the_lead() -> None:
    rng = random.Random(3)
    samples = [
        sample(day, rng.gauss(0, sigma), band, minute)
        for day in range(20)
        for minute in range(3)
        for band, sigma in (((60, 120), 25.0), ((1500, 2400), 300.0))
    ]
    scored = leave_one_day_out(samples)
    for _, group in by_band(scored):
        result = compare(group)
        assert result.v3.pinball_sec < result.v2.pinball_sec
        assert abs(result.v3.coverage - 0.9) < abs(result.v2.coverage - 0.9)
    assert [band for band, _ in by_band(scored)] == [(60, 120), (1500, 2400)]
    assert len(by_day(scored)) == 20


def test_nothing_to_compare_is_an_error() -> None:
    with pytest.raises(ValueError, match="no samples"):
        compare(leave_one_day_out([]))
