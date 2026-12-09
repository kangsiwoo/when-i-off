package com.kangsiwoo.whenioff.external.kakao

import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

private val log = KotlinLogging.logger {}

/** 키 미설정은 503, 카카오 오류는 502 + `kakaoErrorCode` (TAGO/KLID와 같은 규칙, #105). */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class KakaoExceptionAdvice {
    @ExceptionHandler(KakaoNotConfiguredException::class)
    fun handleNotConfigured(e: KakaoNotConfiguredException): ProblemDetail {
        log.error { e.message }
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", NOT_CONFIGURED_DETAIL).apply {
            setProperty("missingKey", "KAKAO_REST_API_KEY")
        }
    }

    @ExceptionHandler(KakaoException::class)
    fun handleKakao(e: KakaoException): ProblemDetail {
        log.warn(e) { "Kakao upstream failure" }
        return problem(HttpStatus.BAD_GATEWAY, "Bad Gateway", "카카오 로컬 API가 실패했습니다: ${e.message}").apply {
            when (e) {
                is KakaoApiException -> setProperty("kakaoErrorCode", e.code)
                is KakaoGatewayException -> setProperty("kakaoErrorCode", "HTTP${e.status}")
                is KakaoNotConfiguredException -> Unit
            }
        }
    }

    private fun problem(
        status: HttpStatus,
        title: String,
        detail: String,
    ): ProblemDetail = ProblemDetail.forStatusAndDetail(status, detail).apply { this.title = title }

    companion object {
        const val NOT_CONFIGURED_DETAIL =
            "카카오 REST API 키가 설정되지 않아 주소를 검색할 수 없습니다 (KAKAO_REST_API_KEY)"
    }
}
