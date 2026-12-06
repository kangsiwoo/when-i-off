package com.kangsiwoo.whenioff.external.odsay

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.kangsiwoo.whenioff.external.http.ExternalHttpExecutor
import com.kangsiwoo.whenioff.external.metrics.CallOutcome
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * ODsay 대중교통 길찾기 클라이언트 (#105). 출발 시각 파라미터는 없다 — 결과는 그 순간 기준의 정적 경로다.
 *
 * 키는 `apiKey` 쿼리 값이라 요청 URL을 로그에 남기지 않는다([ExternalHttpExecutor]). 키 값에 `%`가 있으면 이미
 * 인코딩된 키로 보고 그대로, 없으면 한 번만 인코딩한다(TAGO와 같은 규칙).
 */
class OdsayClient(
    private val executor: ExternalHttpExecutor,
    private val objectMapper: ObjectMapper,
    private val baseUrl: String,
    private val apiKey: String,
) {
    fun searchPubTransPathT(
        originLat: Double,
        originLng: Double,
        destinationLat: Double,
        destinationLng: Double,
    ): OdsaySearchResult {
        if (apiKey.isBlank()) throw OdsayNotConfiguredException()
        val query =
            listOf(
                "SX" to coordinate(originLng),
                "SY" to coordinate(originLat),
                "EX" to coordinate(destinationLng),
                "EY" to coordinate(destinationLat),
                "apiKey" to if (apiKey.contains('%')) apiKey else encode(apiKey),
            ).joinToString("&") { (k, v) -> "$k=$v" }
        val uri = URI.create("${baseUrl.trimEnd('/')}/$OP_SEARCH_PATH?$query")
        val response = executor.get(OP_SEARCH_PATH, uri) { OdsayGatewayException(it.status, it.body) }

        val root =
            try {
                objectMapper.readTree(response.body)
            } catch (e: JsonProcessingException) {
                null
            }
        // 오류는 HTTP 200에 `error` 봉투로 온다. 상태 코드와 상관없이 오류 코드를 읽었으면 api_error.
        val error = root?.let(::errorOf)
        if (error != null) {
            executor.record(OP_SEARCH_PATH, response, CallOutcome.API_ERROR, "code=${error.code} ${error.msg}")
            throw error
        }
        val result = root?.path("result")
        if (result == null || !result.isObject) {
            val outcome = if (response.status in 200..299) CallOutcome.API_ERROR else CallOutcome.HTTP_ERROR
            executor.record(OP_SEARCH_PATH, response, outcome, response.body.take(200))
            throw OdsayGatewayException(response.status, response.body)
        }
        executor.record(OP_SEARCH_PATH, response, CallOutcome.SUCCESS)
        return OdsayParser.parse(result)
    }

    private fun errorOf(root: JsonNode): OdsayApiException? {
        if (!root.isObject) return null
        val error = root.path("error")
        val first =
            when {
                error.isArray -> error.firstOrNull() ?: return null
                error.isObject -> error
                else -> return null
            }
        val code = OdsayParser.text(first, "code") ?: return null
        val msg = OdsayParser.text(first, "msg") ?: OdsayParser.text(first, "message") ?: ""
        return OdsayApiException(code, msg)
    }

    // 지수 표기 없이 그대로. 한국 좌표는 Double.toString으로도 지수 표기가 나오지 않지만 범위를 가정하지 않는다.
    private fun coordinate(value: Double): String = value.toBigDecimal().toPlainString()

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    companion object {
        const val OP_SEARCH_PATH = "searchPubTransPathT"
    }
}
