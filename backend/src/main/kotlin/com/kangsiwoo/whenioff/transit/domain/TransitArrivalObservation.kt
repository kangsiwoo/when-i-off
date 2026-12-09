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

@Entity
@Table(name = "transit_arrival_observations")
class TransitArrivalObservation(
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "transit_line_id", nullable = false)
    var transitLine: TransitLine,
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "stop_id", nullable = false)
    var stop: TransitStop,
    @Column(nullable = false)
    var observedAt: Instant,
    @Column(nullable = false)
    var predictedArrivalAt: Instant,
    @Column(nullable = false)
    var source: String,
    var vehicleNo: String? = null,
    /** 몇 정류장 전인지 (TAGO `arrprevstationcnt`, #109). 폴링 사이에 같은 차를 이어 붙이는 단서. */
    var stopsAway: Int? = null,
    /** 차량 유형 (TAGO `vehicletp` — "저상버스" 등, #109). */
    var vehicleType: String? = null,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null

    @Column(nullable = false, updatable = false)
    val createdAt: Instant = Instant.now()
}
