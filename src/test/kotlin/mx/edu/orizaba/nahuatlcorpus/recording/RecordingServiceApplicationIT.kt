package mx.edu.orizaba.nahuatlcorpus.recording

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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

    @Test
    fun exposesPrometheusScrapeWithoutOpeningOtherActuatorEndpoints() {
        HttpClient.newHttpClient().use { client ->
            fun request(path: String, method: String = "GET", accept: String = "text/plain") = client.send(
                HttpRequest.newBuilder(URI("http://localhost:$port$path"))
                    .header("Accept", accept).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString(),
            )

            assertEquals(200, request("/actuator/health", accept = "*/*").statusCode())
            assertEquals(401, request("/actuator/private-fixture-segment").statusCode())
            assertEquals(401, request("/actuator/env").statusCode())
            assertEquals(401, request("/actuator/prometheus", "POST").statusCode())
            val scrape = request("/actuator/prometheus")
            assertEquals(200, scrape.statusCode())
            assertTrue(scrape.headers().firstValue("Content-Type").orElse("").startsWith("text/plain"))
            assertTrue("jvm_" in scrape.body())
            assertTrue("http_server_requests" in scrape.body())
            assertFalse("private-fixture-segment" in scrape.body())
        }
    }
}
