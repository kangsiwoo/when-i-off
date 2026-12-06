package com.kangsiwoo.whenioff.external.kakao

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class KakaoExceptionAdviceTest {
    private val advice = KakaoExceptionAdvice()

    @Test
    fun `missing key maps to 503 and names the env var`() {
        val problem = advice.handleNotConfigured(KakaoNotConfiguredException())

        assertEquals(503, problem.status)
        assertEquals("KAKAO_REST_API_KEY", problem.properties?.get("missingKey"))
        assertEquals(KakaoExceptionAdvice.NOT_CONFIGURED_DETAIL, problem.detail)
    }

    @Test
    fun `Kakao errors map to 502 and expose kakaoErrorCode`() {
        val api = advice.handleKakao(KakaoApiException(400, "-10", "API limit has been exceeded."))
        assertEquals(502, api.status)
        assertEquals("-10", api.properties?.get("kakaoErrorCode"))

        val gateway = advice.handleKakao(KakaoGatewayException(401, "Unauthorized"))
        assertEquals(502, gateway.status)
        assertEquals("HTTP401", gateway.properties?.get("kakaoErrorCode"))
    }
}
