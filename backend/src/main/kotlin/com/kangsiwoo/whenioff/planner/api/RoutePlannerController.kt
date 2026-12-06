package com.kangsiwoo.whenioff.planner.api

import com.kangsiwoo.whenioff.planner.application.PlannedRouteService
import com.kangsiwoo.whenioff.planner.application.RouteCandidateService
import com.kangsiwoo.whenioff.route.api.CommuteRouteDetailResponse
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/route-planner")
class RoutePlannerController(
    private val candidateService: RouteCandidateService,
    private val plannedRouteService: PlannedRouteService,
) {
    /**
     * 대중교통 경로 후보 (#105, ODsay). 부를 때마다 ODsay를 한 번 부른다(Basic 일 30회). 키가 없으면 503,
     * 그 두 지점으로 경로를 만들 수 없으면(700m 이내, 정류장 없음, 도시 간 이동 …) 422, ODsay 오류는 502.
     */
    @GetMapping("/candidates")
    fun routeCandidates(
        @RequestParam originLat: Double,
        @RequestParam originLng: Double,
        @RequestParam destinationLat: Double,
        @RequestParam destinationLng: Double,
    ): RouteCandidatesResponse = candidateService.candidates(originLat, originLng, destinationLat, destinationLng)

    /** 고른 후보로 경로 + 노선·정류장 + 구간을 한 번에 만든다. 응답은 `GET /commute-routes/{id}`와 같다. */
    @PostMapping("/routes")
    @ResponseStatus(HttpStatus.CREATED)
    fun createPlannedRoute(
        @Valid @RequestBody request: CreatePlannedRouteRequest,
    ): CommuteRouteDetailResponse = plannedRouteService.create(request)
}
