package mx.edu.orizaba.nahuatlcorpus.recording.integration.contribution

import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeNumber
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import io.cucumber.spring.CucumberContextConfiguration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mx.edu.orizaba.nahuatlcorpus.recording.RecordingServiceApplicationIT
import mx.edu.orizaba.nahuatlcorpus.recording.id
import mx.edu.orizaba.nahuatlcorpus.recording.integration.CONTRIBUTIONS
import mx.edu.orizaba.nahuatlcorpus.recording.integration.RecordingHttp
import mx.edu.orizaba.nahuatlcorpus.recording.integration.RecordingTestEnvironment
import mx.edu.orizaba.nahuatlcorpus.recording.integration.data
import mx.edu.orizaba.nahuatlcorpus.recording.integration.document
import mx.edu.orizaba.nahuatlcorpus.recording.integration.sameContent
import mx.edu.orizaba.nahuatlcorpus.recording.integration.contributionVersion
import mx.edu.orizaba.nahuatlcorpus.recording.owner
import mx.edu.orizaba.nahuatlcorpus.recording.wav
import mx.edu.orizaba.nahuatlcorpus.shared.domain.REQUIRED_TAKES
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

private val environment = RecordingTestEnvironment()

@CucumberContextConfiguration
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(RecordingServiceApplicationIT.Containers::class, ContributionCucumberConfiguration.Resources::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ContributionCucumberConfiguration {
    @TestConfiguration(proxyBeanMethods = false)
    class Resources {
        @Bean(destroyMethod = "close")
        fun recordingCucumberEnvironment(): AutoCloseable = environment
    }

    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = environment.configure(registry)
    }
}

class ContributionSteps {
    @LocalServerPort
    private var port: Int = 0
    private val client get() = RecordingHttp(port)
    private val id = id()
    private lateinit var token: String

    @Given("a contributor ready to synchronize an offline draft")
    fun actor() {
        token = environment.token(owner())
    }

    @When("the phone creates the contribution and retries the same draft")
    fun create() {
        assertEquals(201, client.create(token, id).statusCode())
        client.create(token, id).sameContent(true)
    }

    @When("the phone uploads each of the three takes twice")
    fun takes() {
        for (number in 1..REQUIRED_TAKES) {
            val audio = wav((number * 2048).toShort())
            val style = TakeStyle.forTake(requireNotNull(TakeNumber.of(number).getOrNull())).name
            val first = client.upload(token, id, number, audio, style)
            val retry = client.upload(token, id, number, audio, style)
            assertEquals(200, first.statusCode())
            assertEquals(200, retry.statusCode())
            assertEquals(first.data(), retry.data())
        }
    }

    @When("the phone submits and retries with the same version")
    fun submit() {
        val path = "$CONTRIBUTIONS/${id.value}"
        val version = client.request("GET", path, token).contributionVersion()
        assertEquals(REQUIRED_TAKES, version)
        val first = client.submit(token, id, version)
        val retry = client.submit(token, id, version)
        assertEquals(200, first.statusCode())
        assertEquals(200, retry.statusCode())
        assertEquals(first.data(), retry.data())
    }

    @Then("the contribution is submitted and contains exactly three takes")
    fun result() {
        val response = client.request("GET", "$CONTRIBUTIONS/${id.value}?include=takes", token)
        assertEquals(JsonPrimitive("SUBMITTED"), response.data().getValue("attributes").jsonObject["status"])
        assertEquals(REQUIRED_TAKES, assertNotNull(response.document().included).size)
    }

}
