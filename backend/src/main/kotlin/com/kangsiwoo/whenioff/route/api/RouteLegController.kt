package com.kangsiwoo.whenioff.route.api

import com.kangsiwoo.whenioff.route.application.LegArrivalAccuracyService
import com.kangsiwoo.whenioff.route.application.RouteLegService
import jakarta.validation.Valid
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/route-legs")
class RouteLegController(
    private val routeLegService: RouteLegService,
    private val legArrivalAccuracyService: LegArrivalAccuracyService,
) {
    @PutMapping("/{id}/signal-crossings")
    fun replaceSignalCrossings(
        @PathVariable id: Long,
        @Valid @RequestBody request: ReplaceSignalCrossingsRequest,
    ): RouteLegResponse = routeLegService.replaceSignalCrossings(id, request.crossings)

    /** 도착 수집이 살아 있는지와 남은 시간별 예측 오차 (#118). 내 구간이 아니거나 없으면 404, WALK 구간이면 400. 읽기 전용. */
    @GetMapping("/{id}/arrival-accuracy")
    fun arrivalAccuracy(
        @PathVariable id: Long,
    ): LegArrivalAccuracyResponse = legArrivalAccuracyService.accuracy(id)
}
