"""실시간 예측과 시간표를 한 후보 목록으로 합친다 (ALGORITHM 2.2, #117)."""

from __future__ import annotations

from collections.abc import Sequence
from datetime import datetime, timedelta

SAME_DEPARTURE = timedelta(minutes=15)
"""실시간으로 보이는 마지막 차와 시간표 출발이 이 안이면 같은 차로 본다."""


def timetable_outside_realtime(
    departures: Sequence[datetime], observed_at: datetime, predicted: Sequence[datetime]
) -> list[datetime]:
    """실시간 목록과 함께 쓸 시간표 출발. 목록이 비었으면(예측이 없으면) 전부다.

    조회 시각부터 마지막으로 보이는 차까지는 실제 차를 아는 구간이라 시간표를 버린다. 그 뒤의 차는 아직
    목록에 없을 뿐이므로 남긴다 — 버리면 두 시간 뒤가 목표일 때 지금 보이는 차만으로 너무 이른 출발을 낸다.
    조회 전의 출발도 남긴다: 이미 떠난 차는 목록에 없지만, 나갈 시각이 지난 뒤 다시 계산해도 추천이 그대로여야
    한다. 마지막 차의 시간표 자리는 차가 일찍 왔을 때 그 뒤로 남으므로 따로 뺀다(없는 차를 고르게 된다).
    """
    if not predicted or not departures:
        return list(departures)
    last = max(predicted)
    nearest = min(departures, key=lambda d: abs(d - last))
    same = nearest if abs(nearest - last) <= SAME_DEPARTURE else None
    return [d for d in departures if d != same and (d < observed_at or d > last)]
