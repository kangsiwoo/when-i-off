package com.kangsiwoo.whenioff.planner.api

import com.kangsiwoo.whenioff.planner.application.PlaceSearchService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/places")
class PlaceController(
    private val placeSearchService: PlaceSearchService,
) {
    /**
     * 주소·장소 검색 (#105, 카카오 로컬). 주소 검색 → 0건이면 키워드 검색. `query`가 비면 400,
     * 카카오 키가 없으면 503, 카카오 오류는 502.
     */
    @GetMapping
    fun searchPlaces(
        @RequestParam query: String,
    ): List<PlaceResponse> = placeSearchService.search(query)
}
