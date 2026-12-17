package mx.edu.orizaba.nahuatlcorpus.recording.integration

import java.net.URI
import mx.edu.orizaba.nahuatlcorpus.recording.config.S3AudioConfiguration
import mx.edu.orizaba.nahuatlcorpus.recording.config.S3AudioProperties
import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.services.s3.model.CreateBucketRequest
import software.amazon.awssdk.services.s3.model.PutBucketVersioningRequest
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus
import software.amazon.awssdk.services.s3.model.VersioningConfiguration

internal class SeaweedAudioFixture : AutoCloseable {
    private class Server : GenericContainer<Server>(DockerImageName.parse("chrislusf/seaweedfs:4.57"))

    private val server = Server().apply {
        withExposedPorts(8333)
        withCommand("server", "-s3", "-dir=/data", "-ip=127.0.0.1", "-ip.bind=0.0.0.0")
        waitingFor(Wait.forHttp("/status").forPort(8333))
    }

    fun start() {
        server.start()
        client().use { s3 ->
            s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build())
            s3.putBucketVersioning(PutBucketVersioningRequest.builder().bucket(bucket)
                .versioningConfiguration(VersioningConfiguration.builder().status(BucketVersioningStatus.ENABLED).build())
                .build())
        }
    }

    fun client() = S3AudioConfiguration().s3AudioClient(
        S3AudioProperties(URI.create(endpoint), "us-east-1", bucket, accessKey, secretKey),
    )

    fun configure(registry: DynamicPropertyRegistry) {
        registry.add("recording.audio.backend") { "s3" }
        registry.add("recording.audio.s3.endpoint") { endpoint }
        registry.add("recording.audio.s3.bucket") { bucket }
        registry.add("recording.audio.s3.access-key") { accessKey }
        registry.add("recording.audio.s3.secret-key") { secretKey }
    }

    private val endpoint get() = "http://${server.host}:${server.getMappedPort(8333)}"
    override fun close() = server.close()

    companion object {
        const val bucket = "recordings"
        private const val accessKey = "test-access-key"
        private const val secretKey = "test-secret-key"
    }
}
