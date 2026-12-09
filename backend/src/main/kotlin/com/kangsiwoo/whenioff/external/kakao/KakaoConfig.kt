package com.kangsiwoo.whenioff.external.kakao

import com.fasterxml.jackson.databind.ObjectMapper
import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.external.http.ExternalHttpExecutor
import com.kangsiwoo.whenioff.external.metrics.ExternalCallMetrics
import com.kangsiwoo.whenioff.external.metrics.ExternalSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class KakaoConfig {
    @Bean
    fun kakaoLocalClient(
        properties: WioProperties,
        objectMapper: ObjectMapper,
        metrics: ExternalCallMetrics,
    ): KakaoLocalClient {
        val kakao = properties.kakao
        val executor =
            ExternalHttpExecutor(
                restClient = ExternalHttpExecutor.restClient(kakao.connectTimeout, kakao.readTimeout),
                metrics = metrics,
                source = ExternalSource.KAKAO,
                maxRetries = kakao.maxRetries,
                retryBackoff = kakao.retryBackoff,
                secrets = listOf(kakao.restApiKey),
            )
        return KakaoLocalClient(executor, objectMapper, kakao.baseUrl, kakao.restApiKey)
    }
}
