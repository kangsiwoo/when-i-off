-- 버스 도착 관측으로 "그 차가 실제로 정류장에 온 시각"을 만들 수 있게 쌓는다 (#109).
--
-- 지금까지 버스 예측 오차의 정답은 직접 탄 기록(boarding_attempts)뿐이었다. 폴링하는 TAGO 도착예측에서
-- 차가 목록에서 사라진 시각을 정답으로 쓰려면 두 가지가 더 필요하다.
--
-- - stops_away / vehicle_type: TAGO가 주는 몇 정류장 전인지(arrprevstationcnt)와 차량 유형(vehicletp).
--   TAGO는 차량 번호를 주지 않아서, 폴링 사이에 같은 차를 이어 붙이는 단서가 이것뿐이다. NULL은 이 컬럼
--   이전(V9 전)에 쌓인 행이거나 TAGO가 값을 주지 않은 경우
-- - transit_arrival_polls: 성공한 조회마다 한 행(받은 차가 0대여도). 차가 0대인 조회는 관측 행이 없어서
--   "그 시각에 조회했는데 차가 없었다"와 "조회가 실패했다"를 구분할 수 없었다. 실패한 조회는 남기지 않는다.
--   polled_at은 그 조회로 쌓인 관측의 observed_at과 같은 값이다
ALTER TABLE transit_arrival_observations
    ADD COLUMN stops_away INT
        CONSTRAINT chk_transit_arrival_observations_stops_away CHECK (stops_away >= 0),
    ADD COLUMN vehicle_type TEXT;

CREATE TABLE transit_arrival_polls (
    id              BIGSERIAL PRIMARY KEY,
    transit_line_id BIGINT NOT NULL REFERENCES transit_lines(id) ON DELETE CASCADE,
    stop_id         BIGINT NOT NULL REFERENCES transit_stops(id) ON DELETE CASCADE,
    polled_at       TIMESTAMPTZ NOT NULL,
    source          TEXT NOT NULL,
    vehicle_count   INT NOT NULL CONSTRAINT chk_transit_arrival_polls_vehicle_count CHECK (vehicle_count >= 0),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_arrival_polls_lookup
    ON transit_arrival_polls(transit_line_id, stop_id, polled_at);
