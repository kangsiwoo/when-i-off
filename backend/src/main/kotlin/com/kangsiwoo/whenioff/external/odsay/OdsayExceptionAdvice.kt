package com.kangsiwoo.whenioff.external.odsay

import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

private val log = KotlinLogging.logger {}

/**
 * ODsay 오류의 응답 (#105).
 *
 *  - 키 미설정 → 503 (TAGO/KLID와 같다)
 *  - "그 두 지점으로는 경로가 없다"는 코드(-98, -99, 3, 4, 5, 6) → 422. 요청 형식은 맞지만 처리할 수 없는 입력이고,
 *    다시 불러도 같으므로 5xx로 두지 않는다(데스크톱이 다시 시도하지 않게). `detail`은 사용자에게 그대로 보일 한국어 문장
 *  - 그 밖의 오류 코드(500 인증 실패, -8/-9 파라미터 오류 — 서버가 검증한 값이라 우리 쪽 문제)와 비정상 응답 → 502
 *  모든 오류 응답에 `odsayErrorCode`를 싣는다
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class OdsayExceptionAdvice {
    @ExceptionHandler(OdsayNotConfiguredException::class)
    fun handleNotConfigured(e: OdsayNotConfiguredException): ProblemDetail {
        log.error { e.message }
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", NOT_CONFIGURED_DETAIL).apply {
            setProperty("missingKey", "ODSAY_API_KEY")
        }
    }

    @ExceptionHandler(OdsayApiException::class)
    fun handleApi(e: OdsayApiException): ProblemDetail {
        val noRoute = NO_ROUTE_DETAIL[e.code]
        if (noRoute != null) {
            log.info { "ODsay found no route: ${e.message}" }
            return problem(HttpStatus.UNPROCESSABLE_ENTITY, "Unprocessable Entity", noRoute).apply {
                setProperty("odsayErrorCode", e.code)
            }
        }
        log.warn(e) { "ODsay upstream failure" }
        val hint = if (e.msg.contains("ApiKeyAuthFailed")) " — 키와 ODsay 콘솔에 등록한 서버 IP를 확인하세요" else ""
        return problem(HttpStatus.BAD_GATEWAY, "Bad Gateway", "ODsay 경로 검색이 실패했습니다: ${e.message}$hint").apply {
            setProperty("odsayErrorCode", e.code)
        }
    }

    @ExceptionHandler(OdsayGatewayException::class)
    fun handleGateway(e: OdsayGatewayException): ProblemDetail {
        log.warn(e) { "ODsay upstream failure" }
        return problem(HttpStatus.BAD_GATEWAY, "Bad Gateway", "ODsay 경로 검색이 실패했습니다: ${e.message}").apply {
            setProperty("odsayErrorCode", "HTTP${e.status}")
        }
    }

    private fun problem(
        status: HttpStatus,
        title: String,
        detail: String,
    ): ProblemDetail = ProblemDetail.forStatusAndDetail(status, detail).apply { this.title = title }

    companion object {
        const val NOT_CONFIGURED_DETAIL =
            "ODsay API 키가 설정되지 않아 경로 후보를 찾을 수 없습니다 (ODSAY_API_KEY)"

        val NO_ROUTE_DETAIL: Map<String, String> =
            mapOf(
                "-98" to "출발지와 도착지가 700m 안이라 대중교통 경로가 없습니다. 걸어서 가는 경로는 직접 등록하세요.",
                "-99" to "두 지점 사이의 대중교통 경로를 찾지 못했습니다.",
                "3" to "출발지 근처에 정류장이나 역이 없습니다.",
                "4" to "도착지 근처에 정류장이나 역이 없습니다.",
                "5" to "출발지와 도착지 근처에 정류장이나 역이 없습니다.",
                "6" to "ODsay 서비스 지역이 아닙니다.",
            )
    }
}
