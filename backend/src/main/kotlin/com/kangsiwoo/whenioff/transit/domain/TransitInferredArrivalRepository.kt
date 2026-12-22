package com.kangsiwoo.whenioff.transit.domain

import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository

interface TransitInferredArrivalRepository : JpaRepository<TransitInferredArrival, Long> {
    /**
     * (노선, 승차 정류장)의 최근 도착, 새것부터. `idx_inferred_arrivals_lookup`을 뒤에서부터 [limit]만큼만 읽는다.
     * 함께 사라진 차는 `arrived_at`이 같으므로 `seq`로 순서를 고정한다.
     */
    fun findByTransitLineIdAndStopIdOrderByArrivedAtDescSeqDesc(
        transitLineId: Long,
        stopId: Long,
        limit: Limit,
    ): List<TransitInferredArrival>
}
