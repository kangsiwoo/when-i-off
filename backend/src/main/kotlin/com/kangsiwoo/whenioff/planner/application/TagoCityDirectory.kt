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
 * 카카오 행정구역 이름 ↔ TAGO 도시 이름 맞추기 (#107). 규칙은 2026-12-09 실 응답(카카오 `coord2regioncode`, TAGO
 * `getCtyCodeList` 138개)으로 확인했다.
 *
 *  1. 시·군 단위가 먼저다. 카카오 시·군·구 이름의 첫 낱말이 "…시"·"…군"이면(구가 있는 시는 `"화성시 동탄구"`처럼 한
 *     이름) 끝의 시·군을 떼고 TAGO 시·군 이름과 맞춘다. 시·도가 도가 아니어도 그렇다 — 전남·광주가 합쳐져 목포가
 *     `전남광주통합특별시 목포시`로 온다
 *  2. 못 찾았고 시·도가 "…도"면 도 자체가 TAGO 도시인 경우(`제주도`)
 *  3. 아니면 시·도를 TAGO 특별시·광역시 이름과 맞춘다(`인천광역시` ↔ `인천광역시`, `세종특별자치시` ↔ `세종특별시`).
 *     정확히 같지 않으면 한쪽이 다른 쪽을 품는 것(`전남광주통합특별시` ↔ `광주광역시`)
 *
 *  - **경기 광주시와 광주광역시가 둘 다 "광주"**라서 시·군 단계는 특별·광역시 이름과, 시·도 단계는 시·군 이름과
 *    비교하지 않는다
 *  - TAGO는 두 지역을 한 도시로 묶기도 한다(`대전광역시/계룡시`, `원주시/횡성군`). `/`로 나눈 이름 하나하나와 맞추고,
 *    따로 있는 도시(`계룡시`)가 있으면 그쪽을 먼저 둔다
 *  - 같은 이름이 여럿이면 모두 돌려준다. TAGO에 없는 군(강원 `고성군`)이 다른 도의 같은 이름(경남 `고성군`)으로
 *    잡힐 수 있지만, 정류장 좌표 대조(120m)에서 걸러진다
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

        val local = region.depth2.trim().substringBefore(' ')
        if (LOCAL_SUFFIXES.any { local.endsWith(it) && local.length > it.length }) {
            val core = core(local, LOCAL_SUFFIXES)
            val found = cities.filter { city -> localNames(city).any { core(it, LOCAL_SUFFIXES) == core } }
            if (found.isNotEmpty()) return found.sortedBy { it.cityName.contains(SEPARATOR) }
        }

        if (depth1.endsWith("도")) {
            val province = core(depth1, PROVINCE_SUFFIXES)
            return cities.filter { city -> localNames(city).any { core(it, PROVINCE_SUFFIXES) == province } }
        }

        val core = core(depth1, METRO_SUFFIXES)
        val metros = cities.flatMap { city -> metroNames(city).map { city to core(it, METRO_SUFFIXES) } }
        val exact = metros.filter { (_, other) -> other == core }.map { it.first }
        if (exact.isNotEmpty()) return exact.distinct()
        return metros
            .filter { (_, other) -> other.length >= MIN_CORE_LENGTH && (core.contains(other) || other.contains(core)) }
            .map { it.first }
            .distinct()
    }

    private fun names(city: TagoCity): List<String> =
        city.cityName
            .split(SEPARATOR)
            .map(String::trim)
            .filter(String::isNotEmpty)

    private fun metroNames(city: TagoCity): List<String> = names(city).filter(::isMetro)

    private fun localNames(city: TagoCity): List<String> = names(city).filterNot(::isMetro)

    private fun isMetro(name: String): Boolean = METRO_SUFFIXES.any { name.endsWith(it) }

    private fun core(
        name: String,
        suffixes: List<String>,
    ): String {
        val trimmed = name.trim()
        val suffix = suffixes.firstOrNull { trimmed.endsWith(it) && trimmed.length > it.length } ?: return trimmed
        return trimmed.removeSuffix(suffix)
    }

    private const val SEPARATOR = '/'
    private const val MIN_CORE_LENGTH = 2
}
