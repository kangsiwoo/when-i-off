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
 * 성공한 도착예측 조회 한 번 (#109). 받은 차가 0대여도 남긴다 — 차가 목록에서 사라진 것(= 도착)과 조회 실패를
 * 구분하려면 "그 시각에 조회가 성공했다"는 기록이 필요하다. [polledAt]은 그 조회로 쌓인
 * [TransitArrivalObservation.observedAt]과 같다.
 */
@Entity
@Table(name = "transit_arrival_polls")
class TransitArrivalPoll(
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "transit_line_id", nullable = false)
    var transitLine: TransitLine,
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "stop_id", nullable = false)
    var stop: TransitStop,
    @Column(nullable = false)
    var polledAt: Instant,
    @Column(nullable = false)
    var source: String,
    @Column(nullable = false)
    var vehicleCount: Int,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null

    @Column(nullable = false, updatable = false)
    val createdAt: Instant = Instant.now()
}
