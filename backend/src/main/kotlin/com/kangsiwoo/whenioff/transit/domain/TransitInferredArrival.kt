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
 * 폴링 기록에서 추정한 "그 차가 정류장에 온 시각", 차 한 대가 한 행 (#117). analytics가 쓰고 backend는 읽기만 한다.
 * 마지막으로 보인 조회([lastSeenAt])와 처음으로 안 보인 조회([goneAt]) 사이에 도착했다고 보고, [arrivedAt]은 그
 * 가운데 값이다. 같은 조회에서 여러 대가 함께 사라지면 [seq]로 구분한다.
 */
@Entity
@Table(name = "transit_inferred_arrivals")
class TransitInferredArrival(
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "transit_line_id", nullable = false)
    var transitLine: TransitLine,
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "stop_id", nullable = false)
    var stop: TransitStop,
    @Column(nullable = false)
    var arrivedAt: Instant,
    @Column(nullable = false)
    var firstSeenAt: Instant,
    @Column(nullable = false)
    var lastSeenAt: Instant,
    @Column(nullable = false)
    var goneAt: Instant,
    @Column(nullable = false)
    var seq: Int = 1,
    @Column(nullable = false)
    var observationCount: Int,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null

    @Column(nullable = false, updatable = false)
    val createdAt: Instant = Instant.now()
}
