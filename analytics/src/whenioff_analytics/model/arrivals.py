"""폴링한 도착예측에서 "그 차가 정류장에 온 시각"을 추정한다 (ALGORITHM 5.1절, #117).

TAGO는 차량 번호를 주지 않는다. 그래서 한 (노선, 정류장)의 조회를 시간순으로 놓고 같은 차의 관측을
이어 붙인 뒤(`track_vehicles`), 가까이 왔던 차가 목록에서 사라지면 마지막으로 보인 조회와 처음으로 안 보인
조회 사이에 도착했다고 본다(`infer_arrivals`). 조회의 단서는 둘뿐이다.

- `stops_away`(몇 정류장 전)는 한 차에서 늘지 않는다
- 도착 예정 시각은 조회마다 몇 분 안에서 움직인다. TAGO가 값을 갱신하지 않으면 남은 시간이 그대로라 예정
  시각이 조회 간격만큼 뒤로 밀린다

아래 상수의 "실데이터"는 #109부터 쌓은 조회 약 900번(한 노선·정류장)이다.
"""

from __future__ import annotations

from bisect import bisect_right
from collections import Counter
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import datetime, timedelta
from enum import StrEnum
from functools import cache

MAX_SHIFT_SEC = 360.0
"""같은 차로 이을 때 도착 예정 시각이 움직일 수 있는 한계. 실데이터에서 이어지는 조회의 이동은 최대
272초였고, 그다음은 1034초(다른 차)였다."""

LINK_MAX_GAP_SEC = 300.0
"""이보다 오래 안 보인 차는 잇지 않는다. 차는 약 11정류장(30분 이상) 전부터 목록에 들어오므로, 5분 안에는
못 보던 차가 갑자기 가까이 올 수 없어 "비슷한 자리의 차 = 같은 차"가 성립한다. 한두 번 빠진 조회(최대
195초)와 목록에서 잠깐 빠졌다 돌아온 차는 여기서 이어진다."""

ARRIVAL_MAX_GAP_SEC = 150.0
"""마지막으로 보인 조회와 안 보인 조회의 간격이 이보다 길면 도착으로 쓰지 않는다. 조회 한 번이 빠진 간격
(약 127초, 최대 140초)까지 받는다. 가운데 값의 오차는 간격의 절반이라 최대 75초다."""

CLOSE_STOPS_AWAY = 1
"""이만큼 가까이 왔던 차만 "사라짐 = 도착"으로 읽는다. 실데이터에서 조회가 끊기지 않은 채 사라진 차는
19대였고 17대가 1정류장 전이었다. 나머지 둘은 7·11정류장 전으로, 30분 거리의 차가 1~2분 만에 올 수는
없으니 도착이 아니다. 2~6정류장 전에 사라진 차는 없었다."""

CLOSE_LEAD_SEC = 135.0
"""`stops_away`가 비어 있을 때의 대용. 실데이터의 1정류장 전은 남은 시간 13~134초, 2정류장 전은 139초부터다.
정류장 수가 있으면 이 값은 보지 않는다 — 예측이 얼마나 틀렸는지로 정답을 고르면 오차 표본이 치우친다."""


@dataclass(frozen=True)
class SeenVehicle:
    """조회 한 번에 받은 차 한 대."""

    stops_away: int | None
    predicted_at: datetime


@dataclass(frozen=True)
class Poll:
    """성공한 조회 한 번. 받은 차가 0대일 수 있다."""

    polled_at: datetime
    vehicles: tuple[SeenVehicle, ...]


@dataclass(frozen=True)
class Sighting:
    """차 한 대가 조회 한 번에 보인 것."""

    observed_at: datetime
    vehicle: SeenVehicle

    @property
    def lead_sec(self) -> float:
        """그 예측에서 도착까지 남은 시간."""
        return (self.vehicle.predicted_at - self.observed_at).total_seconds()


Track = tuple[Sighting, ...]
"""같은 차로 이은 관측들 (시간순, 1개 이상)."""


@dataclass(frozen=True)
class InferredArrival:
    track: Track
    arrived_at: datetime
    """`last_seen_at`과 `gone_at`의 가운데."""
    gone_at: datetime
    seq: int
    """같은 조회를 끝으로 함께 사라진 차들의 순번 (1부터, 도착 예정 시각 순)."""

    @property
    def first_seen_at(self) -> datetime:
        return self.track[0].observed_at

    @property
    def last_seen_at(self) -> datetime:
        return self.track[-1].observed_at


class NoArrival(StrEnum):
    """도착으로 쓰지 않은 이유."""

    STILL_VISIBLE = "still_visible"
    """마지막 조회에 아직 보인다."""
    INTERRUPTED = "interrupted"
    """사라진 때를 좁힐 수 없다 (조회가 끊겼거나 폴링 창이 끝났다)."""
    VANISHED_FAR = "vanished_far"
    """멀리 있을 때 사라졌다."""


def match_vehicles(
    previous: Sequence[SeenVehicle], current: Sequence[SeenVehicle], now: datetime
) -> list[int | None]:
    """`current`의 차마다 같은 차인 `previous`의 인덱스 (새 차면 `None`). `now`는 `current`의 조회 시각.

    모든 짝짓기 중 아래 비용(초²)의 합이 가장 작은 것을 고른다. 차마다 가까운 것부터 고르면, 앞차가 도착한
    조회에서 붙어 오던 뒤차의 관측을 앞차가 가져가 뒤차가 도착한 것으로 뒤집힌다.

    - 이은 차: 도착 예정 시각이 움직인 폭
    - 사라진 차: 예정 시각이 `now`보다 남은 만큼. 이미 올 때가 된 차는 0이라, 붙어 오는 차 중에서는 앞차가
      먼저 사라진 것으로 읽는다
    - 새로 보인 차: `MAX_SHIFT_SEC`. 이을 수 있으면 언제나 잇는 쪽이 싸다

    제곱이라 엇갈려 잇는 것보다 순서대로 잇는 것이 늘 싸다. 모든 경우를 정확히 푼다. 뒤의 차가 더는 이을 수
    없는 `previous`는 상태에서 지우므로, `current`가 예정 시각 순이면 한꺼번에 붙어 있는 차 수만큼만 갈라진다
    (안 지우면 2분 간격 노선에서 조회 한 번에 수십 초가 걸린다).
    """
    gone = [min(max((v.predicted_at - now).total_seconds(), 0.0), MAX_SHIFT_SEC) ** 2 for v in previous]
    shifts = [[_shift_sec(before, after) for before in previous] for after in current]
    # reachable[i]: current[i:] 가운데 하나라도 이을 수 있는 previous의 비트
    reachable = [0] * (len(current) + 1)
    for i in reversed(range(len(current))):
        linkable = sum(1 << j for j, shift in enumerate(shifts[i]) if shift is not None)
        reachable[i] = reachable[i + 1] | linkable

    @cache
    def best(index: int, used: int) -> tuple[float, tuple[int | None, ...]]:
        """`current[index:]`를 잇는 최소 비용. 사라진 차의 비용은 이은 차에서 빼는 것으로 센다."""
        if index == len(current):
            return 0.0, ()
        later = reachable[index + 1]
        rest, links = best(index + 1, used & later)
        chosen: tuple[float, tuple[int | None, ...]] = (MAX_SHIFT_SEC**2 + rest, (None, *links))
        for candidate, shift in enumerate(shifts[index]):
            if shift is None or used & 1 << candidate:
                continue
            rest, links = best(index + 1, (used | 1 << candidate) & later)
            cost = shift**2 - gone[candidate] + rest
            if cost < chosen[0]:
                chosen = (cost, (candidate, *links))
        return chosen

    return list(best(0, 0)[1])


def _shift_sec(before: SeenVehicle, after: SeenVehicle) -> float | None:
    """같은 차일 때 예정 시각이 움직인 폭(초). 같은 차일 수 없으면 `None`."""
    if (
        before.stops_away is not None
        and after.stops_away is not None
        and after.stops_away > before.stops_away
    ):
        return None
    shift = abs((after.predicted_at - before.predicted_at).total_seconds())
    return shift if shift <= MAX_SHIFT_SEC else None


def track_vehicles(polls: Iterable[Poll]) -> list[Track]:
    """한 (노선, 정류장)의 조회들을 차별로 잇는다. 조회와 그 안의 차는 정렬돼 있지 않아도 된다.

    바로 앞 조회에 보인 차부터 잇고, 남은 관측만 그보다 전에 사라진 차와 잇는다. 한꺼번에 견주면 방금 도착한
    앞차가 예정 시각이 더 가깝다는 이유로 뒤차의 관측을 가져가, 아직 오는 중인 뒤차가 도착한 것이 된다.
    """
    finished: list[list[Sighting]] = []
    active: list[list[Sighting]] = []
    previous_at: datetime | None = None
    for poll in sorted(polls, key=lambda p: p.polled_at):
        oldest = poll.polled_at - timedelta(seconds=LINK_MAX_GAP_SEC)
        finished += [track for track in active if track[-1].observed_at < oldest]
        active = [track for track in active if track[-1].observed_at >= oldest]
        visible = [track for track in active if track[-1].observed_at == previous_at]
        dropped = [track for track in active if track[-1].observed_at != previous_at]
        unlinked = sorted(poll.vehicles, key=_vehicle_order)
        for tracks in (visible, dropped):
            links = match_vehicles([track[-1].vehicle for track in tracks], unlinked, poll.polled_at)
            for vehicle, link in zip(unlinked, links, strict=True):
                if link is not None:
                    tracks[link].append(Sighting(poll.polled_at, vehicle))
            unlinked = [vehicle for vehicle, link in zip(unlinked, links, strict=True) if link is None]
        active += [[Sighting(poll.polled_at, vehicle)] for vehicle in unlinked]
        previous_at = poll.polled_at
    return sorted((tuple(track) for track in finished + active), key=_track_order)


def _vehicle_order(vehicle: SeenVehicle) -> tuple[datetime, int]:
    return vehicle.predicted_at, -1 if vehicle.stops_away is None else vehicle.stops_away


def _track_order(track: Track) -> tuple[datetime, datetime, int, datetime]:
    return track[-1].observed_at, *_vehicle_order(track[-1].vehicle), track[0].observed_at


def infer_arrivals(polls: Iterable[Poll]) -> tuple[list[InferredArrival], Counter[NoArrival]]:
    """도착으로 볼 수 있는 차와, 나머지 차를 쓰지 않은 이유별 대수."""
    ordered = sorted(polls, key=lambda p: p.polled_at)
    times = [p.polled_at for p in ordered]
    arrivals: list[InferredArrival] = []
    skipped: Counter[NoArrival] = Counter()
    seqs: Counter[datetime] = Counter()
    for track in track_vehicles(ordered):
        last_seen_at = track[-1].observed_at
        after = bisect_right(times, last_seen_at)
        if after == len(times):
            skipped[NoArrival.STILL_VISIBLE] += 1
            continue
        gone_at = times[after]
        if (gone_at - last_seen_at).total_seconds() > ARRIVAL_MAX_GAP_SEC:
            skipped[NoArrival.INTERRUPTED] += 1
            continue
        if not _is_close(track[-1]):
            skipped[NoArrival.VANISHED_FAR] += 1
            continue
        seqs[last_seen_at] += 1
        arrivals.append(
            InferredArrival(
                track=track,
                arrived_at=last_seen_at + (gone_at - last_seen_at) / 2,
                gone_at=gone_at,
                seq=seqs[last_seen_at],
            )
        )
    return arrivals, skipped


def _is_close(sighting: Sighting) -> bool:
    stops_away = sighting.vehicle.stops_away
    if stops_away is None:
        return sighting.lead_sec <= CLOSE_LEAD_SEC
    return stops_away <= CLOSE_STOPS_AWAY
