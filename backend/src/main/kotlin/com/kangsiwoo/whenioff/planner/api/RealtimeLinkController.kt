package com.kangsiwoo.whenioff.planner.api

import com.kangsiwoo.whenioff.planner.application.RealtimeLinkService
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/commute-routes")
class RealtimeLinkController(
    private val realtimeLinkService: RealtimeLinkService,
) {
    /**
     * 플래너로 만든 버스 구간을 TAGO 노선·정류장으로 바꿔 실시간 도착예측을 받게 한다 (#107). 여러 번 불러도 된다 —
     * 이미 연결된 구간은 건너뛴다. 카카오·TAGO 키가 없으면 503, 외부 오류는 502(TAGO `tagoResultCode` 포함).
     */
    @PostMapping("/{id}/realtime-link")
    fun linkRealtime(
        @PathVariable id: Long,
    ): RealtimeLinkResponse = realtimeLinkService.link(id)
}
