"""폴링 기록 → 차별 추적 → 추정 도착 (#117). 모두 합성 데이터다."""

from __future__ import annotations

import random
from collections import Counter
from datetime import datetime, timedelta

import pytest

from conftest import kst
from whenioff_analytics.model.arrivals import (
    ARRIVAL_MAX_GAP_SEC,
    LINK_MAX_GAP_SEC,
    NoArrival,
    Poll,
    SeenVehicle,
    infer_arrivals,
    match_vehicles,
    track_vehicles,
)

T0 = kst("2026-09-22 08:00")


def at(sec: float) -> datetime:
    return T0 + timedelta(seconds=sec)


def bus(stops_away: int | None, predicted_sec: float) -> SeenVehicle:
    """`predicted_sec`는 T0부터 도착 예정 시각까지(초). 남은 시간이 아니다."""
    return SeenVehicle(stops_away, at(predicted_sec))


def poll(sec: float, *vehicles: SeenVehicle) -> Poll:
    return Poll(at(sec), vehicles)


# ---------------------------------------------------------------------------
# 도착으로 읽는 경우
# ---------------------------------------------------------------------------


def test_a_close_vehicle_that_disappears_arrived_between_the_two_polls() -> None:
    arrivals, skipped = infer_arrivals(
        [poll(0, bus(3, 200)), poll(60, bus(2, 190)), poll(120, bus(1, 200)), poll(180), poll(240)]
    )
    (arrival,) = arrivals
    assert (arrival.first_seen_at, arrival.last_seen_at, arrival.gone_at) == (at(0), at(120), at(180))
    assert arrival.arrived_at == at(150)
    assert len(arrival.track) == 3
    assert not skipped


def test_input_order_does_not_matter() -> None:
    polls = [
        poll(0, bus(1, 40), bus(11, 2000)),
        poll(60, bus(11, 2060)),
        poll(120, bus(10, 1950)),
    ]
    shuffled = [Poll(p.polled_at, tuple(reversed(p.vehicles))) for p in reversed(polls)]
    assert infer_arrivals(shuffled) == infer_arrivals(polls)
    assert track_vehicles(shuffled) == track_vehicles(polls)


def test_one_missed_poll_still_bounds_the_arrival() -> None:
    (arrival,), _ = infer_arrivals([poll(0, bus(1, 90)), poll(127)])
    assert arrival.arrived_at == at(63.5)


def test_predictions_that_stop_updating_drift_by_the_poll_gap_and_still_link() -> None:
    """TAGO가 남은 시간을 갱신하지 않으면 예정 시각이 조회 간격만큼 계속 밀린다."""
    polls = [poll(t, bus(1, t + 100)) for t in (0, 60, 120, 180)] + [poll(240)]
    (arrival,), _ = infer_arrivals(polls)
    assert len(arrival.track) == 4


def test_two_vehicles_gone_in_the_same_poll_are_two_arrivals_with_a_sequence() -> None:
    arrivals, _ = infer_arrivals([poll(0, bus(1, 50), bus(1, 20)), poll(60)])
    assert [(a.seq, a.track[0].vehicle.predicted_at) for a in arrivals] == [(1, at(20)), (2, at(50))]
    assert {a.arrived_at for a in arrivals} == {at(30)}


@pytest.mark.parametrize(("lead", "arrived"), [(100, True), (400, False)])
def test_without_stops_away_closeness_falls_back_to_the_lead(lead: float, arrived: bool) -> None:
    arrivals, skipped = infer_arrivals([poll(0, bus(None, lead)), poll(60)])
    assert bool(arrivals) is arrived
    assert skipped[NoArrival.VANISHED_FAR] == (0 if arrived else 1)


# ---------------------------------------------------------------------------
# 도착으로 읽으면 안 되는 경우
# ---------------------------------------------------------------------------


def test_a_gap_too_long_to_bound_the_arrival_is_not_an_arrival() -> None:
    just_right = infer_arrivals([poll(0, bus(1, 60)), poll(ARRIVAL_MAX_GAP_SEC)])
    assert len(just_right[0]) == 1
    too_long = infer_arrivals([poll(0, bus(1, 60)), poll(ARRIVAL_MAX_GAP_SEC + 1)])
    assert too_long == ([], Counter({NoArrival.INTERRUPTED: 1}))


def test_the_end_of_the_polling_window_is_not_an_arrival() -> None:
    # 창이 끝날 때 1정류장 전이던 차. 다음 조회는 열 시간 뒤다.
    arrivals, skipped = infer_arrivals([poll(0, bus(1, 60)), poll(36_000)])
    assert arrivals == []
    assert skipped == Counter({NoArrival.INTERRUPTED: 1})


def test_a_vehicle_in_the_latest_poll_has_not_arrived() -> None:
    arrivals, skipped = infer_arrivals([poll(0, bus(2, 150)), poll(60, bus(1, 140))])
    assert arrivals == []
    assert skipped == Counter({NoArrival.STILL_VISIBLE: 1})


def test_a_vehicle_that_vanishes_far_away_has_not_arrived() -> None:
    arrivals, skipped = infer_arrivals(
        [poll(0, bus(11, 2300)), poll(60, bus(11, 2360)), poll(120), poll(180)]
    )
    assert arrivals == []
    assert skipped == Counter({NoArrival.VANISHED_FAR: 1})


def test_a_vehicle_that_drops_out_of_one_poll_and_returns_arrives_once() -> None:
    polls = [poll(0, bus(1, 100)), poll(60), poll(120, bus(1, 170)), poll(180)]
    (arrival,), skipped = infer_arrivals(polls)
    assert (arrival.first_seen_at, arrival.last_seen_at) == (at(0), at(120))
    assert not skipped


def test_an_interruption_inside_a_track_splits_it() -> None:
    """노트북이 잠든 사이는 잇지 않는다. 뒤쪽 조각만 도착을 내고 앞 조각은 버린다."""
    gap = LINK_MAX_GAP_SEC + 60
    polls = [poll(0, bus(5, 700)), poll(gap, bus(3, 690)), poll(gap + 60, bus(1, 520)), poll(gap + 120)]
    (arrival,), skipped = infer_arrivals(polls)
    assert arrival.first_seen_at == at(gap)
    assert skipped == Counter({NoArrival.INTERRUPTED: 1})


def test_no_polls_no_arrivals() -> None:
    assert infer_arrivals([]) == ([], Counter())
    assert infer_arrivals([poll(0), poll(60)]) == ([], Counter())


# ---------------------------------------------------------------------------
# 같은 차 잇기
# ---------------------------------------------------------------------------


def test_the_next_vehicle_does_not_inherit_the_track_of_the_one_that_arrived() -> None:
    """앞차가 1정류장 전에서 사라진 조회에 새 차가 11정류장 전으로 들어온다. 목록 순서는 뒤바뀌어 있다."""
    polls = [
        poll(0, bus(1, 30)),
        poll(60, bus(11, 2100), bus(1, 75)),
        poll(120, bus(11, 2160)),
        poll(180, bus(10, 2000)),
    ]
    (arrival,), _ = infer_arrivals(polls)
    assert (len(arrival.track), arrival.last_seen_at) == (2, at(60))
    assert sorted(len(t) for t in track_vehicles(polls)) == [2, 3]


def test_when_a_bunched_pair_shrinks_the_front_vehicle_is_the_one_gone() -> None:
    """앞차(예정 30초)가 도착하고, 뒤차(예정 160초)의 예측이 80초로 당겨졌다.

    남은 관측은 앞차의 예정에 더 가까워(50초 대 80초), 가까운 것끼리만 이으면 뒤차가 도착한 것으로 뒤집힌다.
    """
    before = [bus(1, 30), bus(2, 160)]
    assert match_vehicles(before, [bus(1, 80)], now=at(60)) == [1]


def test_a_vehicle_that_already_arrived_does_not_take_over_the_one_behind_it() -> None:
    """앞차(예정 170초)는 일찍 와서 60초 조회에 없다. 뒤차의 예정이 130 → 190초로 밀리면 떠난 앞차의 예정에 더
    가깝다. 뒤차를 앞차로 이으면 뒤차가 90초에 도착한 것이 된다."""
    polls = [poll(0, bus(1, 170), bus(2, 180)), poll(60, bus(1, 130)), poll(120, bus(1, 190)), poll(180)]
    arrivals, skipped = infer_arrivals(polls)
    assert [(a.last_seen_at, a.gone_at, len(a.track)) for a in arrivals] == [
        (at(0), at(60), 1),
        (at(120), at(180), 3),
    ]
    assert not skipped


def test_many_visible_vehicles_do_not_blow_up() -> None:
    """2분 간격으로 40분 앞까지 보이는 노선. 모든 부분집합을 세면 조회 한 번에 수십 초가 걸린다."""
    count = 40
    before = [bus(1 + i, 120 * i + 50) for i in range(count)]
    after = [bus(1 + i, 120 * i + 70) for i in range(count)]
    assert match_vehicles(before, after, now=at(0)) == list(range(count))


def test_matching_minimises_the_total_not_the_nearest_pair_first() -> None:
    # 가장 가까운 쌍(100→90)부터 이으면 나머지가 0→200으로 엇갈린다.
    before = [bus(3, 0), bus(3, 100)]
    assert match_vehicles(before, [bus(3, 90), bus(3, 200)], now=at(-60)) == [0, 1]


def test_more_stops_or_a_prediction_far_off_is_another_vehicle() -> None:
    assert match_vehicles([bus(2, 300)], [bus(3, 300)], now=at(60)) == [None]
    assert match_vehicles([bus(7, 1400)], [bus(2, 340)], now=at(60)) == [None]


def test_random_bunched_traffic_is_recovered() -> None:
    """차 간격 1~12분, 예측이 남은 시간의 10%쯤 틀리고, 조회 열에 하나가 빠지고, 목록이 섞여 있어도
    차 대수가 맞고 진짜 도착이 추정 구간 안에 든다."""
    rng = random.Random(117)
    truth = []
    t = 1500.0
    while t < 20_000:
        truth.append(t)
        t += rng.choice([rng.uniform(60, 180), rng.uniform(420, 720)])
    bias = {arrival: rng.gauss(0, 0.06) for arrival in truth}

    polls = []
    now = 0.0
    while now < truth[-1] + 300:
        seen = []
        for arrival in truth:
            left = arrival - now
            if 0 < left < 1500:
                noisy = left * (1 + bias[arrival] + rng.gauss(0, 0.03))
                seen.append(bus(1 + int(left // 140), now + noisy))
        rng.shuffle(seen)
        polls.append(poll(now, *seen))
        now += 127 if rng.random() < 0.1 else rng.uniform(60, 65)

    arrivals, skipped = infer_arrivals(polls)
    assert len(arrivals) == len(truth)
    assert not skipped
    for found, actual in zip(arrivals, truth, strict=True):
        assert found.last_seen_at <= at(actual) <= found.gone_at
        assert found.track[0].lead_sec > 1000  # 처음부터 끝까지 한 차로 이어졌다
