package com.kangsiwoo.whenioff.route.api

import com.kangsiwoo.whenioff.transit.domain.TransitInferredArrival
import com.kangsiwoo.whenioff.transit.domain.TransitLeadTimeCalibration
import java.time.Instant

/**
 * TRANSIT 구간 하나의 도착 수집 상태와 예측 정확도 (#118, API.md "도착 수집과 예측 정확도"). 키는 (노선, 승차 정류장)이다.
 * 수집이 살아 있는지는 화면이 [generatedAt]과 [lastPolledAt]의 차이, [pollingIdle]로 판단한다.
 */
data class LegArrivalAccuracyResponse(
    val routeLegId: Long,
    /** 이 응답을 만든 서버 시각. "몇 분 전"을 브라우저 시계와 무관하게 셀 수 있게 준다. */
    val generatedAt: Instant,
    /** 폴러가 도착예측을 조회할 수 있는 구간인가 (실시간 API에 이어진 버스). false면 새로 쌓이는 기록이 없다. */
    val realtime: Boolean,
    /** 폴링이 켜져 있고 지금은 조회 시간대 밖이라 조회가 없는 것이 정상인가. false인데 조회가 끊겼으면 멈춘 것이다. */
    val pollingIdle: Boolean,
    /** 마지막으로 **성공한** 조회 시각. 한 번도 없으면 생략. */
    val lastPolledAt: Instant?,
    /** 그 조회에서 받은 차 대수(0일 수 있다). 조회가 한 번도 없으면 생략. */
    val lastPollVehicleCount: Int?,
    /** 최근 24시간의 성공한 조회 수. */
    val pollsLast24h: Int,
    /** 추정한 도착, 새것부터 최대 20대. */
    val recentArrivals: List<InferredArrivalResponse>,
    /** 도착까지 남은 시간 구간별 예측 오차, 도착에 가까운 구간부터. */
    val leadTimeRows: List<LeadTimeCalibrationRowResponse>,
)

/** 차 한 대의 추정 도착. 실제 도착은 `lastSeenAt`과 `goneAt` 사이이고 `arrivedAt`은 그 가운데 값이다. */
data class InferredArrivalResponse(
    val arrivedAt: Instant,
    val lastSeenAt: Instant,
    val goneAt: Instant,
) {
    companion object {
        fun from(arrival: TransitInferredArrival) =
            InferredArrivalResponse(
                arrivedAt = arrival.arrivedAt,
                lastSeenAt = arrival.lastSeenAt,
                goneAt = arrival.goneAt,
            )
    }
}

/** 남은 시간 `[leadStartSec, leadEndSec)`에 본 예측의 오차. `biasSec`은 실제 − 예측(초), `sampleCount`는 차 대수다. */
data class LeadTimeCalibrationRowResponse(
    val leadStartSec: Int,
    val leadEndSec: Int,
    val biasSec: Int,
    val stddevSec: Int,
    val sampleCount: Int,
    val updatedAt: Instant,
) {
    companion object {
        fun from(row: TransitLeadTimeCalibration) =
            LeadTimeCalibrationRowResponse(
                leadStartSec = row.leadStartSec,
                leadEndSec = row.leadEndSec,
                biasSec = row.biasSec,
                stddevSec = row.stddevSec,
                sampleCount = row.sampleCount,
                updatedAt = row.updatedAt,
            )
    }
}
