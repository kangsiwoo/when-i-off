package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.kakao.KakaoLocalClient
import com.kangsiwoo.whenioff.external.kakao.KakaoRegion
import com.kangsiwoo.whenioff.external.tago.bus.TagoBusRouteApi
import com.kangsiwoo.whenioff.external.tago.bus.TagoCity
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 좌표의 행정구역 이름과, 그 구역에 맞는 TAGO 도시 후보. 후보가 비면 TAGO가 덮지 않는 곳(서울 등)이다. */
data class CityLookup(
    val regionName: String?,
    val cities: List<TagoCity>,
)

/**
 * 좌표 → TAGO `cityCode` 후보 (#107). 카카오 `coord2regioncode`로 구역 이름을 얻고, TAGO 도시 목록과 이름으로 맞춘다.
 *
 * TAGO 도시 목록은 거의 바뀌지 않으므로 메모리에 하루 둔다(빈 목록은 담지 않는다). 코드 체계가 달라(TAGO 경기 `31240`,
 * 법정동 `41590`) 코드로는 맞출 수 없어 이름을 쓴다 — 규칙은 [TagoCityMatcher].
 */
@Component
class TagoCityDirectory(
    private val kakao: KakaoLocalClient,
    private val routeApi: TagoBusRouteApi,
    private val clock: Clock,
) {
    private var cached: List<TagoCity> = emptyList()
    private var cachedAt: Instant = Instant.MIN

    fun citiesAt(point: LatLng): CityLookup {
        val regions = kakao.regionsOf(point.lat, point.lng)
        val region = regions.firstOrNull { it.regionType == LEGAL_REGION } ?: regions.firstOrNull()
        if (region == null) return CityLookup(null, emptyList())
        return CityLookup(region.label(), TagoCityMatcher.match(region, cities()))
    }

    private fun cities(): List<TagoCity> =
        synchronized(this) {
            val now = clock.instant()
            if (cached.isEmpty() || Duration.between(cachedAt, now) >= CACHE_TTL) {
                val fetched = routeApi.getCtyCodeList()
                if (fetched.isNotEmpty()) {
                    cached = fetched
                    cachedAt = now
                }
                return fetched.ifEmpty { cached }
            }
            cached
        }

    private fun KakaoRegion.label(): String = listOf(depth1, depth2).filter { it.isNotBlank() }.joinToString(" ")

    companion object {
        private const val LEGAL_REGION = "B"
        private val CACHE_TTL: Duration = Duration.ofDays(1)
    }
}

/**
 * 카카오 행정구역 이름 ↔ TAGO 도시 이름 맞추기 (#107).
 *
 *  - 시·도가 "…도"(경기도, 강원특별자치도 …)면 시·군 단위로 맞춘다. 카카오는 구가 있는 시를 `"수원시 팔달구"`처럼
 *    주므로 첫 낱말만 쓴다. 이름 끝의 "시"·"군"을 떼고 비교한다(`화성시` = `화성`). 시·군으로 못 찾으면 도 자체가
 *    TAGO 도시인 경우(제주 등)를 본다
 *  - 아니면(특별시·광역시·특별자치시 …) 시·도 단위로 맞춘다. **경기 광주시와 광주광역시가 둘 다 "광주"**라서 단계를
 *    섞지 않는다 — 시·도 단계는 TAGO의 특별시·광역시 이름하고만 비교한다
 *  - 이름이 통합 등으로 바뀌어 정확히 같지 않으면(카카오 `전남광주통합특별시` ↔ TAGO `광주광역시`) 한쪽이 다른 쪽을
 *    품는 것을 후보로 둔다. 틀린 도시가 섞여도 정류장 좌표 대조에서 걸러진다
 *  - 같은 이름이 여럿이면(강원·경남 `고성군`) 모두 돌려준다
 */
object TagoCityMatcher {
    private val METRO_SUFFIXES = listOf("통합특별시", "특별자치시", "특별시", "광역시")
    private val LOCAL_SUFFIXES = listOf("시", "군")
    private val PROVINCE_SUFFIXES = listOf("특별자치도", "도")

    fun match(
        region: KakaoRegion,
        cities: List<TagoCity>,
    ): List<TagoCity> {
        val depth1 = region.depth1.trim()
        if (depth1.isEmpty()) return emptyList()
        val metros = cities.filter { isMetro(it.cityName) }
        val locals = cities.filter { !isMetro(it.cityName) }

        if (depth1.endsWith("도")) {
            val local = region.depth2.trim().substringBefore(' ')
            if (local.isNotEmpty()) {
                val core = core(local, LOCAL_SUFFIXES)
                val found = locals.filter { core(it.cityName, LOCAL_SUFFIXES) == core }
                if (found.isNotEmpty()) return found
            }
            val province = core(depth1, PROVINCE_SUFFIXES)
            return locals.filter { core(it.cityName, PROVINCE_SUFFIXES) == province }
        }

        val core = core(depth1, METRO_SUFFIXES)
        val exact = metros.filter { core(it.cityName, METRO_SUFFIXES) == core }
        if (exact.isNotEmpty()) return exact
        return metros.filter {
            val other = core(it.cityName, METRO_SUFFIXES)
            other.length >= MIN_CORE_LENGTH && (core.contains(other) || other.contains(core))
        }
    }

    private fun isMetro(name: String): Boolean = METRO_SUFFIXES.any { name.trim().endsWith(it) }

    private fun core(
        name: String,
        suffixes: List<String>,
    ): String {
        val trimmed = name.trim()
        val suffix = suffixes.firstOrNull { trimmed.endsWith(it) && trimmed.length > it.length } ?: return trimmed
        return trimmed.removeSuffix(suffix)
    }

    private const val MIN_CORE_LENGTH = 2
}
