package com.kangsiwoo.whenioff.common.config

import org.flywaydb.core.Flyway
import org.flywaydb.core.api.exception.FlywayValidateException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.ActiveProfiles
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

/**
 * 새 릴리스가 마이그레이션을 적용한 DB에 이전 jar를 다시 띄우는 상황 (#120). 앱의 Flyway 설정을 그대로 쓰되, 앱 테이블을
 * 건드리지 않게 별도 스키마와 임시 폴더의 빈 마이그레이션으로 돌린다. 이전 jar에 없는 파일은 지워서 흉내 낸다.
 */
@SpringBootTest
@ActiveProfiles("test")
class FlywayRollbackIT
    @Autowired
    constructor(
        private val appFlyway: Flyway,
        private val jdbcTemplate: JdbcTemplate,
    ) {
        @TempDir
        lateinit var migrations: Path

        @BeforeEach
        fun newRelease() {
            dropSchema()
            listOf("V1__init", "V2__add", "V3__newer", "R__newer_seed").forEach {
                migrations.resolve("$it.sql").writeText("SELECT 1;")
            }
            flyway().migrate()
        }

        @AfterEach
        fun dropSchema() {
            jdbcTemplate.execute("DROP SCHEMA IF EXISTS $SCHEMA CASCADE")
        }

        @Test
        fun `an older jar starts on a database a newer release has migrated and seeded`() {
            remove("V3__newer")
            remove("R__newer_seed")

            flyway().migrate()
        }

        @Test
        fun `a missing versioned migration still fails`() {
            remove("V1__init")

            assertThrows<FlywayValidateException> { flyway().migrate() }
        }

        private fun remove(name: String) = migrations.resolve("$name.sql").deleteExisting()

        private fun flyway(): Flyway =
            Flyway
                .configure()
                .configuration(appFlyway.configuration)
                .schemas(SCHEMA)
                .locations("filesystem:$migrations")
                .load()

        companion object {
            const val SCHEMA = "flyway_rollback_it"
        }
    }
