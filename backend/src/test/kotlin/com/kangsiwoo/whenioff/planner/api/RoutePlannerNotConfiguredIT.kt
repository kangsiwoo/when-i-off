package com.kangsiwoo.whenioff.planner.api

import com.kangsiwoo.whenioff.common.auth.ApiTokenFilter
import com.kangsiwoo.whenioff.common.config.WioProperties
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/** test 프로필은 카카오·ODsay 키를 비워 둔다 — 키가 없으면 그 API만 503이고 앱은 뜬다 (#105). */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RoutePlannerNotConfiguredIT
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val properties: WioProperties,
    ) {
        @Test
        fun `place search is 503 naming the missing Kakao key`() {
            mockMvc
                .perform(get("/api/v1/places").param("query", "동탄역").header(ApiTokenFilter.HEADER, properties.apiToken))
                .andExpect(status().isServiceUnavailable)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.missingKey").value("KAKAO_REST_API_KEY"))
        }

        @Test
        fun `route candidates are 503 naming the missing ODsay key`() {
            mockMvc
                .perform(
                    get("/api/v1/route-planner/candidates")
                        .param("originLat", "37.2")
                        .param("originLng", "127.09")
                        .param("destinationLat", "37.49")
                        .param("destinationLng", "127.1")
                        .header(ApiTokenFilter.HEADER, properties.apiToken),
                ).andExpect(status().isServiceUnavailable)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.missingKey").value("ODSAY_API_KEY"))
        }
    }
