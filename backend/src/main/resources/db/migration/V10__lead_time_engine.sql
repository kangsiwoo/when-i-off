-- 예측 엔진 v3의 정답과 보정 (#117). 둘 다 analytics가 쓰고 backend는 읽기만 한다.
--
-- transit_inferred_arrivals: 폴링 기록에서 추정한 "그 차가 정류장에 온 시각". 차 한 대가 한 행이다.
-- TAGO는 차량 번호를 주지 않아서 조회(transit_arrival_polls) 사이에 같은 차를 이어 붙이고, 마지막으로 보인
-- 조회(last_seen_at)와 처음으로 안 보인 조회(gone_at) 사이에 도착했다고 본다. arrived_at은 그 가운데 값이다.
-- 같은 조회에서 두 대가 함께 사라질 수 있어 seq로 구분한다.
CREATE TABLE transit_inferred_arrivals (
    id                BIGSERIAL PRIMARY KEY,
    transit_line_id   BIGINT NOT NULL REFERENCES transit_lines(id) ON DELETE CASCADE,
    stop_id           BIGINT NOT NULL REFERENCES transit_stops(id) ON DELETE CASCADE,
    arrived_at        TIMESTAMPTZ NOT NULL,
    first_seen_at     TIMESTAMPTZ NOT NULL,
    last_seen_at      TIMESTAMPTZ NOT NULL,
    gone_at           TIMESTAMPTZ NOT NULL,
    seq               INT NOT NULL DEFAULT 1 CHECK (seq >= 1),
    observation_count INT NOT NULL CHECK (observation_count >= 1),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_transit_inferred_arrivals_order
        CHECK (first_seen_at <= last_seen_at AND last_seen_at < gone_at
               AND arrived_at BETWEEN last_seen_at AND gone_at),
    UNIQUE (transit_line_id, stop_id, last_seen_at, seq)
);

CREATE INDEX idx_inferred_arrivals_lookup
    ON transit_inferred_arrivals(transit_line_id, stop_id, arrived_at);

-- transit_lead_time_calibration: 예측 시점에서 도착까지 남은 시간 구간 [lead_start_sec, lead_end_sec)별 예측 오차
-- (실제 − 예측, 초). 30분 전 예측과 2분 전 예측은 오차가 다르다. sample_count는 관측 수가 아니라 차 대수다.
CREATE TABLE transit_lead_time_calibration (
    id              BIGSERIAL PRIMARY KEY,
    transit_line_id BIGINT NOT NULL REFERENCES transit_lines(id) ON DELETE CASCADE,
    stop_id         BIGINT NOT NULL REFERENCES transit_stops(id) ON DELETE CASCADE,
    lead_start_sec  INT NOT NULL CHECK (lead_start_sec >= 0),
    lead_end_sec    INT NOT NULL,
    bias_sec        INT NOT NULL,
    stddev_sec      INT NOT NULL CHECK (stddev_sec > 0),
    sample_count    INT NOT NULL CHECK (sample_count >= 1),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_transit_lead_time_calibration_range CHECK (lead_end_sec > lead_start_sec),
    UNIQUE (transit_line_id, stop_id, lead_start_sec)
);
