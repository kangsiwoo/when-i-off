package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.api.BadRequestException
import com.kangsiwoo.whenioff.external.kakao.KakaoAddress
import com.kangsiwoo.whenioff.external.kakao.KakaoLocalClient
import com.kangsiwoo.whenioff.external.kakao.KakaoPlace
import com.kangsiwoo.whenioff.planner.api.PlaceKind
import com.kangsiwoo.whenioff.planner.api.PlaceResponse
import org.springframework.stereotype.Service

/**
 * 주소·장소 → 좌표 (#105). 주소 검색을 먼저 하고, 결과가 없으면 키워드(장소) 검색을 한다 — "동탄역"처럼 주소가 아닌
 * 입력은 주소 검색이 0건이다. 결과는 카카오 순서(정확도순) 그대로다.
 */
@Service
class PlaceSearchService(
    private val kakao: KakaoLocalClient,
) {
    fun search(query: String): List<PlaceResponse> {
        val q = query.trim()
        if (q.isEmpty()) throw BadRequestException("query must not be blank")
        if (q.length > MAX_QUERY_LENGTH) throw BadRequestException("query must be at most $MAX_QUERY_LENGTH characters")
        val addresses = kakao.searchAddress(q)
        if (addresses.isNotEmpty()) return addresses.map(::fromAddress)
        return kakao.searchKeyword(q).map(::fromPlace)
    }

    private fun fromAddress(a: KakaoAddress) =
        PlaceResponse(
            name = a.buildingName ?: a.roadAddress ?: a.addressName,
            address = a.jibunAddress ?: a.addressName.takeIf { a.roadAddress != it },
            roadAddress = a.roadAddress,
            category = null,
            lat = a.lat,
            lng = a.lng,
            kind = PlaceKind.ADDRESS,
        )

    private fun fromPlace(p: KakaoPlace) =
        PlaceResponse(
            name = p.placeName,
            address = p.addressName,
            roadAddress = p.roadAddressName,
            category = p.categoryName,
            lat = p.lat,
            lng = p.lng,
            kind = PlaceKind.PLACE,
        )

    companion object {
        const val MAX_QUERY_LENGTH = 100
    }
}
