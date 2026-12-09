package com.kangsiwoo.whenioff.external.odsay

import com.fasterxml.jackson.databind.ObjectMapper
import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.external.http.ExternalHttpExecutor
import com.kangsiwoo.whenioff.external.metrics.ExternalCallMetrics
import com.kangsiwoo.whenioff.external.metrics.ExternalSource
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class OdsayConfig {
    @Bean
    fun odsayClient(
        properties: WioProperties,
        objectMapper: ObjectMapper,
        metrics: ExternalCallMetrics,
    ): OdsayClient {
        val odsay = properties.odsay
        val executor =
            ExternalHttpExecutor(
                restClient = ExternalHttpExecutor.restClient(odsay.connectTimeout, odsay.readTimeout),
                metrics = metrics,
                source = ExternalSource.ODSAY,
                maxRetries = odsay.maxRetries,
                retryBackoff = odsay.retryBackoff,
                secrets = listOf(odsay.apiKey),
            )
        return OdsayClient(executor, objectMapper, odsay.baseUrl, odsay.apiKey)
    }
}
