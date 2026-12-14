package mx.edu.orizaba.nahuatlcorpus.recording.config

import java.net.URI
import java.nio.file.Path
import java.time.Duration
import mx.edu.orizaba.nahuatlcorpus.recording.adapters.S3AudioStore
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.http.apache.ApacheHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client

@ConfigurationProperties("recording.audio.s3")
class S3AudioProperties(
    val endpoint: URI,
    val region: String,
    val bucket: String,
    val accessKey: String,
    val secretKey: String,
    val pathStyle: Boolean = true,
)

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "recording.audio", name = ["backend"], havingValue = "s3")
@EnableConfigurationProperties(S3AudioProperties::class, RecordingProperties::class)
class S3AudioConfiguration {
    @Bean(destroyMethod = "close")
    fun s3AudioClient(properties: S3AudioProperties): S3Client {
        require(properties.endpoint.scheme in setOf("http", "https") && properties.endpoint.host != null)
        require(listOf(properties.region, properties.bucket, properties.accessKey, properties.secretKey).none(String::isBlank))
        return S3Client.builder()
            .endpointOverride(properties.endpoint)
            .region(Region.of(properties.region))
            .credentialsProvider(StaticCredentialsProvider.create(
                AwsBasicCredentials.create(properties.accessKey, properties.secretKey),
            ))
            .forcePathStyle(properties.pathStyle)
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            .httpClientBuilder(ApacheHttpClient.builder().maxConnections(8)
                .connectionTimeout(Duration.ofSeconds(3))
                .connectionAcquisitionTimeout(Duration.ofSeconds(3))
                .socketTimeout(Duration.ofSeconds(15)))
            .overrideConfiguration { it.apiCallAttemptTimeout(Duration.ofSeconds(20)).apiCallTimeout(Duration.ofSeconds(45)) }
            .build()
    }

    @Bean
    fun s3AudioStore(client: S3Client, properties: S3AudioProperties, recording: RecordingProperties) =
        S3AudioStore(client, properties.bucket, Path.of(System.getProperty("java.io.tmpdir"), "recording-audio"), recording.maxTakeBytes)
}
