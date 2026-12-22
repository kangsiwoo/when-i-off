package com.kangsiwoo.whenioff.transit.domain

import org.springframework.data.jpa.repository.JpaRepository
import java.time.Instant

/** 아래 조회는 모두 `idx_arrival_polls_lookup`(노선, 정류장, `polled_at`)을 탄다. */
interface TransitArrivalPollRepository : JpaRepository<TransitArrivalPoll, Long> {
    /** 마지막으로 성공한 조회. 한 번도 없으면 null. */
    fun findFirstByTransitLineIdAndStopIdOrderByPolledAtDesc(
        transitLineId: Long,
        stopId: Long,
    ): TransitArrivalPoll?

    fun countByTransitLineIdAndStopIdAndPolledAtGreaterThanEqual(
        transitLineId: Long,
        stopId: Long,
        from: Instant,
    ): Long
}
