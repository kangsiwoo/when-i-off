package com.kangsiwoo.whenioff.external.kakao

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.kangsiwoo.whenioff.external.http.ExternalHttpExecutor
import com.kangsiwoo.whenioff.external.http.ExternalResponse
import com.kangsiwoo.whenioff.external.metrics.CallOutcome
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** 주소 검색(`/v2/local/search/address.json`) 결과 한 건. 좌표는 WGS84. */
data class KakaoAddress(
    /** 입력에 따라 지번 또는 도로명 전체 주소. */
    val addressName: String,
    /** `REGION` / `ROAD` / `REGION_ADDR` / `ROAD_ADDR`. */
    val addressType: String?,
    val lat: Double,
    val lng: Double,
    /** 지번 주소 상세의 `address_name`. */
    val jibunAddress: String?,
    /** 도로명 주소 상세의 `address_name`. */
    val roadAddress: String?,
    /** 도로명 주소의 건물 이름. 없으면 null. */
    val buildingName: String?,
)

/** 키워드 검색(`/v2/local/search/keyword.json`) 결과 한 건. */
data class KakaoPlace(
    val id: String?,
    val placeName: String,
    val categoryName: String?,
    val addressName: String?,
    val roadAddressName: String?,
    val lat: Double,
    val lng: Double,
)

/**
 * 좌표 → 행정구역(`/v2/local/geo/coord2regioncode.json`) 결과 한 건 (#107). `regionType`은 `B`(법정동)·`H`(행정동).
 *
 * 실 응답에서 본 것(2026-12): 구가 있는 시는 `depth2`가 `"수원시 팔달구"`·`"화성시 동탄구"`처럼 시와 구를 함께 준다.
 * 세종은 `depth2`가 빈 문자열이다. 광주는 `depth1`이 `"전남광주통합특별시"`다.
 */
data class KakaoRegion(
    val regionType: String,
    val depth1: String,
    val depth2: String,
    val depth3: String,
    val code: String?,
)

/**
 * 카카오 로컬 API 클라이언트 (#105). 키는 `Authorization: KakaoAK {key}` 헤더로만 보내 URL·로그에 남지 않는다.
 *
 * 좌표(`x`=경도, `y`=위도)는 문자열로 온다. 숫자로 읽을 수 없는 문서는 버린다 — 좌표 없는 결과는 고를 수 없다.
 */
class KakaoLocalClient(
    private val executor: ExternalHttpExecutor,
    private val objectMapper: ObjectMapper,
    private val baseUrl: String,
    private val restApiKey: String,
) {
    fun searchAddress(
        query: String,
        size: Int = DEFAULT_SIZE,
    ): List<KakaoAddress> =
        documents(OP_ADDRESS, "/v2/local/search/address.json", searchQuery(query, size.coerceIn(1, MAX_ADDRESS_SIZE)))
            .mapNotNull { doc ->
                val lat = coordinate(doc, "y") ?: return@mapNotNull null
                val lng = coordinate(doc, "x") ?: return@mapNotNull null
                val road = doc.path("road_address")
                KakaoAddress(
                    addressName = text(doc, "address_name") ?: return@mapNotNull null,
                    addressType = text(doc, "address_type"),
                    lat = lat,
                    lng = lng,
                    jibunAddress = text(doc.path("address"), "address_name"),
                    roadAddress = text(road, "address_name"),
                    buildingName = text(road, "building_name"),
                )
            }

    fun searchKeyword(
        query: String,
        size: Int = DEFAULT_SIZE,
    ): List<KakaoPlace> =
        documents(OP_KEYWORD, "/v2/local/search/keyword.json", searchQuery(query, size.coerceIn(1, MAX_KEYWORD_SIZE)))
            .mapNotNull { doc ->
                val lat = coordinate(doc, "y") ?: return@mapNotNull null
                val lng = coordinate(doc, "x") ?: return@mapNotNull null
                KakaoPlace(
                    id = text(doc, "id"),
                    placeName = text(doc, "place_name") ?: return@mapNotNull null,
                    categoryName = text(doc, "category_name"),
                    addressName = text(doc, "address_name"),
                    roadAddressName = text(doc, "road_address_name"),
                    lat = lat,
                    lng = lng,
                )
            }

    /** 좌표가 속한 행정구역. 서비스 지역 밖(해외 좌표 등)이면 카카오가 400 `code=-2`를 준다 → [KakaoApiException]. */
    fun regionsOf(
        lat: Double,
        lng: Double,
    ): List<KakaoRegion> =
        documents(OP_REGION, "/v2/local/geo/coord2regioncode.json", "x=$lng&y=$lat").mapNotNull { doc ->
            KakaoRegion(
                regionType = text(doc, "region_type") ?: return@mapNotNull null,
                depth1 = text(doc, "region_1depth_name") ?: return@mapNotNull null,
                depth2 = text(doc, "region_2depth_name").orEmpty(),
                depth3 = text(doc, "region_3depth_name").orEmpty(),
                code = text(doc, "code"),
            )
        }

    private fun searchQuery(
        query: String,
        size: Int,
    ): String = "query=${encode(query)}&size=$size"

    private fun documents(
        op: String,
        path: String,
        queryString: String,
    ): List<JsonNode> {
        if (restApiKey.isBlank()) throw KakaoNotConfiguredException()
        val uri = URI.create("${baseUrl.trimEnd('/')}$path?$queryString")
        val response =
            executor.get(op, uri, mapOf("Authorization" to "KakaoAK $restApiKey")) {
                KakaoGatewayException(it.status, it.body)
            }
        val root = parse(op, response)
        val docs = root.path("documents")
        if (!docs.isArray) {
            executor.record(op, response, CallOutcome.API_ERROR, "documents missing")
            throw KakaoGatewayException(response.status, response.body)
        }
        executor.record(op, response, CallOutcome.SUCCESS)
        return docs.toList()
    }

    // 2xx가 아니면 오류 봉투를 읽는다. 읽으면 api_error, 못 읽으면 http_error (CallOutcome 참고).
    private fun parse(
        op: String,
        response: ExternalResponse,
    ): JsonNode {
        val root =
            try {
                objectMapper.readTree(response.body)
            } catch (e: JsonProcessingException) {
                null
            }
        if (response.status in 200..299) {
            if (root == null || !root.isObject) {
                executor.record(op, response, CallOutcome.API_ERROR, "unreadable body")
                throw KakaoGatewayException(response.status, response.body)
            }
            return root
        }
        val error = root?.let(::errorOf)
        if (error == null) {
            executor.record(op, response, CallOutcome.HTTP_ERROR, response.body.take(200))
            throw KakaoGatewayException(response.status, response.body)
        }
        val (code, msg) = error
        executor.record(op, response, CallOutcome.API_ERROR, "code=$code $msg")
        throw KakaoApiException(response.status, code, msg)
    }

    private fun errorOf(root: JsonNode): Pair<String, String>? {
        if (!root.isObject) return null
        text(root, "code")?.let { return it to (text(root, "msg") ?: text(root, "message") ?: "") }
        text(root, "errorType")?.let { return it to (text(root, "message") ?: text(root, "msg") ?: "") }
        return null
    }

    private fun coordinate(
        node: JsonNode,
        field: String,
    ): Double? = text(node, field)?.toDoubleOrNull()?.takeIf { it.isFinite() }

    private fun text(
        node: JsonNode,
        field: String,
    ): String? {
        val v = node.path(field)
        if (v.isMissingNode || v.isNull || v.isContainerNode) return null
        return v.asText().trim().ifBlank { null }
    }

    // 공백은 `+` 대신 `%20`으로 — 쿼리의 `+`를 공백으로 풀지 않는 서버도 있다. 리터럴 `+`는 URLEncoder가 `%2B`로 바꾼다.
    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    companion object {
        const val OP_ADDRESS = "search/address"
        const val OP_KEYWORD = "search/keyword"
        const val OP_REGION = "geo/coord2regioncode"
        const val DEFAULT_SIZE = 10
        private const val MAX_ADDRESS_SIZE = 30
        private const val MAX_KEYWORD_SIZE = 15
    }
}
