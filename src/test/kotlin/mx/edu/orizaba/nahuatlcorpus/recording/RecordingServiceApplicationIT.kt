package mx.edu.orizaba.nahuatlcorpus.recording

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Import
import org.springframework.context.ApplicationContext
import org.springframework.boot.test.web.server.LocalServerPort
import mx.edu.orizaba.nahuatlcorpus.recording.integration.RecordingHttp
import mx.edu.orizaba.nahuatlcorpus.recording.integration.assertError
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import org.testcontainers.postgresql.PostgreSQLContainer
import kotlin.test.assertNotNull

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = [
    "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://localhost:1/jwks", "recording.feed.token=",
])
@Import(RecordingServiceApplicationIT.Containers::class)
class RecordingServiceApplicationIT {
    @TestConfiguration(proxyBeanMethods = false)
    class Containers {
        @Bean
        @ServiceConnection
        fun postgres(): PostgreSQLContainer = PostgreSQLContainer("postgres:17-alpine")
    }

    @LocalServerPort private var port: Int = 0
    @Autowired lateinit var context: ApplicationContext

    @Test
    fun contextLoadsAndMigrates() {
        assertNotNull(context.getBean(RecordingServiceApplication::class.java))
        RecordingHttp(port).request("GET", "/internal/v1/events", "fixture")
            .assertError(ErrorCode.AUTHENTICATION_REQUIRED)
    }
}
