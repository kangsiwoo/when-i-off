"""폴링 기록(`transit_arrival_polls` + 관측) 읽기와 `transit_inferred_arrivals` 쓰기 (#117)."""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from datetime import datetime, timedelta

from whenioff_analytics.io.calibration import sync_rows
from whenioff_analytics.io.db import Connection
from whenioff_analytics.io.walking import UpsertCounts
from whenioff_analytics.model.arrivals import InferredArrival, Poll, SeenVehicle

SOURCE = "TAGO_ARVL"
"""추적의 상수와 보정은 TAGO 목록에 맞춘 값이다. 다른 소스가 섞이면 같은 차가 두 번 보인다."""

REALTIME_MAX_AGE = timedelta(minutes=2)
"""이보다 오래된 조회는 실시간 후보로 쓰지 않는다. backend의 탑승 시도 예측 스냅샷과 같은 기준이다 (#54)."""

StopKey = tuple[int, int]
"""(transit_line_id, stop_id)"""

# 관측은 그 조회와 observed_at이 같다. 차가 0대인 조회도 있어야 "사라졌다"를 알 수 있어 조회 쪽에서
# LEFT JOIN한다. V9 전의 관측은 조회 행이 없어 저절로 빠진다.
_POLLS_SQL = """
SELECT p.transit_line_id, p.stop_id, p.polled_at, o.stops_away, o.predicted_arrival_at
FROM transit_arrival_polls p
LEFT JOIN transit_arrival_observations o
    ON o.transit_line_id = p.transit_line_id AND o.stop_id = p.stop_id
   AND o.observed_at = p.polled_at AND o.source = p.source
WHERE p.source = %(source)s
  AND (%(since)s::timestamptz IS NULL OR p.polled_at >= %(since)s::timestamptz)
ORDER BY p.transit_line_id, p.stop_id, p.polled_at, o.id
"""

# 가장 최근 조회가 0대면 결과도 0행이다. 관측만 보면 그 앞 조회의(이미 떠난) 차를 집게 된다.
_LATEST_SQL = """
SELECT o.observed_at, o.predicted_arrival_at
FROM transit_arrival_observations o
WHERE o.transit_line_id = %(line)s AND o.stop_id = %(stop)s AND o.source = %(source)s
  AND o.observed_at = (
      SELECT max(p.polled_at) FROM transit_arrival_polls p
      WHERE p.transit_line_id = %(line)s AND p.stop_id = %(stop)s AND p.source = %(source)s
        AND p.polled_at BETWEEN %(oldest)s AND %(now)s
  )
ORDER BY o.predicted_arrival_at
"""

_KEYS_SQL = """
SELECT id, transit_line_id, stop_id, last_seen_at, seq
FROM transit_inferred_arrivals
WHERE (%(since)s::timestamptz IS NULL OR last_seen_at >= %(since)s::timestamptz)
"""

_UPSERT_SQL = """
INSERT INTO transit_inferred_arrivals
    (transit_line_id, stop_id, arrived_at, first_seen_at, last_seen_at, gone_at, seq, observation_count)
VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
ON CONFLICT (transit_line_id, stop_id, last_seen_at, seq) DO UPDATE SET
    arrived_at = EXCLUDED.arrived_at,
    first_seen_at = EXCLUDED.first_seen_at,
    gone_at = EXCLUDED.gone_at,
    observation_count = EXCLUDED.observation_count
WHERE (transit_inferred_arrivals.arrived_at, transit_inferred_arrivals.first_seen_at,
       transit_inferred_arrivals.gone_at, transit_inferred_arrivals.observation_count)
    IS DISTINCT FROM
      (EXCLUDED.arrived_at, EXCLUDED.first_seen_at, EXCLUDED.gone_at, EXCLUDED.observation_count)
RETURNING (xmax = 0) AS inserted
"""


@dataclass(frozen=True)
class RealtimeSnapshot:
    """가장 최근 조회 한 번이 준 차들의 도착 예정 시각 (이른 순, 1대 이상)."""

    observed_at: datetime
    predicted: tuple[datetime, ...]


def load_polls(conn: Connection, since: datetime | None = None) -> dict[StopKey, list[Poll]]:
    """`since`부터의 조회를 (노선, 정류장)마다 시간순으로."""
    grouped: dict[StopKey, dict[datetime, list[SeenVehicle]]] = {}
    with conn.cursor() as cur:
        cur.execute(_POLLS_SQL, {"source": SOURCE, "since": since})
        for line_id, stop_id, polled_at, stops_away, predicted_at in cur.fetchall():
            polls = grouped.setdefault((int(line_id), int(stop_id)), {})
            vehicles = polls.setdefault(polled_at, [])
            if predicted_at is not None:
                vehicles.append(SeenVehicle(None if stops_away is None else int(stops_away), predicted_at))
    return {
        key: [Poll(polled_at, tuple(vehicles)) for polled_at, vehicles in polls.items()]
        for key, polls in grouped.items()
    }


def load_realtime_snapshot(
    conn: Connection, transit_line_id: int, stop_id: int, now: datetime
) -> RealtimeSnapshot | None:
    """`now`에 알 수 있던 가장 최근 조회의 차들. 조회가 없거나 오래됐거나 차가 0대면 `None`."""
    with conn.cursor() as cur:
        cur.execute(
            _LATEST_SQL,
            {
                "line": transit_line_id,
                "stop": stop_id,
                "source": SOURCE,
                "oldest": now - REALTIME_MAX_AGE,
                "now": now,
            },
        )
        rows = cur.fetchall()
    if not rows:
        return None
    return RealtimeSnapshot(observed_at=rows[0][0], predicted=tuple(row[1] for row in rows))


def save_inferred_arrivals(
    conn: Connection, since: datetime | None, arrivals: Mapping[StopKey, Sequence[InferredArrival]]
) -> UpsertCounts:
    """차마다 한 행으로 upsert하고, `last_seen_at`이 `since` 이후인 행 중 이번에 나오지 않은 것은 지운다."""
    params = [
        (
            line_id,
            stop_id,
            a.arrived_at,
            a.first_seen_at,
            a.last_seen_at,
            a.gone_at,
            a.seq,
            len(a.track),
        )
        for (line_id, stop_id), found in arrivals.items()
        for a in found
    ]
    keys = {
        (line_id, stop_id, last_seen_at, seq) for line_id, stop_id, _, _, last_seen_at, _, seq, _ in params
    }
    return sync_rows(
        conn, _KEYS_SQL, keys, _UPSERT_SQL, params, "transit_inferred_arrivals", {"since": since}
    )
