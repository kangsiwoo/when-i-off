package com.kangsiwoo.whenioff.transit.domain

import org.springframework.data.jpa.repository.JpaRepository

interface TransitLeadTimeCalibrationRepository : JpaRepository<TransitLeadTimeCalibration, Long> {
    /** (노선, 승차 정류장)의 모든 남은 시간 구간, 도착에 가까운 것부터. */
    fun findByTransitLineIdAndStopIdOrderByLeadStartSecAsc(
        transitLineId: Long,
        stopId: Long,
    ): List<TransitLeadTimeCalibration>
}
