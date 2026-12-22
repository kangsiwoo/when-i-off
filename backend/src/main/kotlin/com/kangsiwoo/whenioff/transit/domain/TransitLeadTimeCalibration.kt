package com.kangsiwoo.whenioff.transit.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.ManyToOne
import jakarta.persistence.Table
import java.time.Instant

/**
 * 예측 시점에서 도착까지 남은 시간 구간 `[leadStartSec, leadEndSec)`별 예측 오차(실제 − 예측, 초) (#117).
 * analytics가 쓰고 backend는 읽기만 한다. [sampleCount]는 관측 수가 아니라 차 대수다.
 */
@Entity
@Table(name = "transit_lead_time_calibration")
class TransitLeadTimeCalibration(
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "transit_line_id", nullable = false)
    var transitLine: TransitLine,
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "stop_id", nullable = false)
    var stop: TransitStop,
    @Column(nullable = false)
    var leadStartSec: Int,
    @Column(nullable = false)
    var leadEndSec: Int,
    @Column(nullable = false)
    var biasSec: Int,
    @Column(nullable = false)
    var stddevSec: Int,
    @Column(nullable = false)
    var sampleCount: Int,
    @Column(nullable = false)
    var updatedAt: Instant = Instant.now(),
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null
}
