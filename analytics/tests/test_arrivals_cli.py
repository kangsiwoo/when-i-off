"""`derive-arrivals`의 조립 (#117). DB는 가짜다."""

from __future__ import annotations

from collections.abc import Iterator
from contextlib import contextmanager
from datetime import datetime, timedelta
from typing import Any

import pytest
from typer.testing import CliRunner

from conftest import kst
from whenioff_analytics import cli
from whenioff_analytics.io.walking import UpsertCounts
from whenioff_analytics.model.arrivals import InferredArrival, Poll, SeenVehicle

runner = CliRunner()


class FakeConnection:
    def rollback(self) -> None:
        pass


def trip(arrives: datetime, late_sec: float) -> list[Poll]:
    """20분 전부터 1분마다 보인 차 한 대와, 사라진 뒤의 조회 하나. 예측은 끝까지 `late_sec`만큼 일렀다."""
    predicted = arrives - timedelta(seconds=late_sec)
    polls = [
        Poll(arrives - timedelta(seconds=30 + 60 * i), (SeenVehicle(1 + i // 2, predicted),))
        for i in reversed(range(20))
    ]
    return [*polls, Poll(arrives + timedelta(seconds=30), ())]


@pytest.fixture
def fake_db(monkeypatch: pytest.MonkeyPatch) -> dict[str, Any]:
    state: dict[str, Any] = {"polls": {}, "since": [], "saved": []}

    @contextmanager
    def connect() -> Iterator[FakeConnection]:
        yield FakeConnection()

    def load(_conn: object, since: datetime | None = None) -> dict[tuple[int, int], list[Poll]]:
        state["since"].append(since)
        return {k: [p for p in v if since is None or p.polled_at >= since] for k, v in state["polls"].items()}

    def save(
        _conn: object, since: datetime | None, arrivals: dict[tuple[int, int], list[InferredArrival]]
    ) -> UpsertCounts:
        state["saved"].append((since, arrivals))
        return UpsertCounts(sum(map(len, arrivals.values())), 0, 0, 0)

    monkeypatch.setattr(cli, "connect", connect)
    monkeypatch.setattr(cli, "load_polls", load)
    monkeypatch.setattr(cli, "save_inferred_arrivals", save)
    return state


def test_from_keeps_whole_tracks_of_vehicles_seen_across_midnight(fake_db: dict[str, Any]) -> None:
    before, across = kst("2026-09-22 23:50"), kst("2026-09-23 00:05")
    fake_db["polls"] = {(7, 100): [*trip(before, 0), *trip(across, 0)[9:]], (8, 100): trip(before, 0)}
    result = runner.invoke(cli.app, ["derive-arrivals", "--from", "2026-09-23"])
    assert result.exit_code == 0, result.output

    midnight = kst("2026-09-23 00:00")
    assert fake_db["since"] == [midnight - cli.TRACK_LOOKBACK]
    ((since, saved),) = fake_db["saved"]
    assert since == midnight
    # 자정 전에 끝난 차는 이번 범위가 아니다. 자정을 넘긴 차는 자정 전 관측까지 이어져 있다.
    assert saved[(8, 100)] == []
    (arrival,) = saved[(7, 100)]
    assert arrival.arrived_at == across
    assert arrival.first_seen_at < midnight


def test_dry_run_reports_without_writing(fake_db: dict[str, Any]) -> None:
    fake_db["polls"] = {(7, 100): trip(kst("2026-09-22 08:00"), 0)[:-1]}
    result = runner.invoke(cli.app, ["derive-arrivals", "--dry-run"])
    assert result.exit_code == 0, result.output
    assert "not used 1 (still_visible 1)" in result.output
    assert fake_db["saved"] == []


def test_bad_arguments_exit_2(fake_db: dict[str, Any]) -> None:
    assert runner.invoke(cli.app, ["derive-arrivals", "--from", "9/22"]).exit_code == 2
