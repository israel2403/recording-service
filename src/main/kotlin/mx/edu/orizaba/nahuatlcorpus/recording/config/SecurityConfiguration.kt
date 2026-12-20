package mx.edu.orizaba.nahuatlcorpus.recording.config

import java.time.Instant
import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletResponse
import mx.edu.orizaba.nahuatlcorpus.recording.api.ApiErrors
import mx.edu.orizaba.nahuatlcorpus.recording.domain.Problem
import mx.edu.orizaba.nahuatlcorpus.shared.domain.UserId
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorCode
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.ErrorSource
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.JSON_API_MEDIA_TYPE
import mx.edu.orizaba.nahuatlcorpus.shared.jsonapi.getOrNull
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.AccessDeniedHandler

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    @Bean
    fun decoder(@Value("\${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") uri: String): NimbusJwtDecoder {
        val decoder = NimbusJwtDecoder.withJwkSetUri(uri).jwsAlgorithms {
            it.clear()
            it.add(SignatureAlgorithm.ES384)
        }.build()
        decoder.setJwtValidator(DelegatingOAuth2TokenValidator(
            JwtValidators.createDefaultWithIssuer("nahuatl-corpus"),
            OAuth2TokenValidator<Jwt> { jwt ->
                val audience = jwt.audience.orEmpty()
                val accepted = if (jwt.isUploadGrant()) audience == listOf(UPLOAD_AUDIENCE) && jwt.uploadCutoff() != null
                else audience.contains("nahuatl-corpus")
                if (jwt.expiresAt != null && accepted && jwt.subject?.let { UserId.parse(it).getOrNull() } != null
                ) OAuth2TokenValidatorResult.success()
                else OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token"))
            },
        ))
        return decoder
    }

    @Bean
    fun recordingChain(http: HttpSecurity): SecurityFilterChain {
        val converter = JwtAuthenticationConverter()
        converter.setJwtGrantedAuthoritiesConverter { jwt ->
            if (jwt.isUploadGrant()) listOf(SimpleGrantedAuthority("ROLE_$UPLOAD_GRANT"))
            else jwt.recordingRoles().map { SimpleGrantedAuthority("ROLE_$it") }
        }
        return http
            .authorizeHttpRequests { rules ->
                rules.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                    .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                    .requestMatchers(HttpMethod.GET, "/actuator/prometheus").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/catalog/**", "/api/v1/contributions/{id}/takes/{n}/audio")
                    .hasAnyRole("CONTRIBUTOR", "SPECIALIST")
                    // A freed phone's upload grant: create, resume, send audio and submit its own older recordings.
                    .requestMatchers(HttpMethod.POST, "/api/v1/contributions").hasAnyRole("CONTRIBUTOR", UPLOAD_GRANT)
                    .requestMatchers(HttpMethod.GET, "/api/v1/contributions/{id}").hasAnyRole("CONTRIBUTOR", "SPECIALIST", UPLOAD_GRANT)
                    .requestMatchers(HttpMethod.PATCH, "/api/v1/contributions/{id}").hasAnyRole("CONTRIBUTOR", UPLOAD_GRANT)
                    .requestMatchers(HttpMethod.PUT, "/api/v1/contributions/{id}/takes/{n}/audio")
                    .hasAnyRole("CONTRIBUTOR", UPLOAD_GRANT)
                    .requestMatchers("/api/v1/**").hasRole("CONTRIBUTOR")
                    .anyRequest().denyAll()
            }
            .csrf { it.disable() }
            .requestCache { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .exceptionHandling { it.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden) }
            .oauth2ResourceServer {
                it.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden)
                    .jwt { jwt -> jwt.jwtAuthenticationConverter(converter) }
            }
            .build()
    }

    private val unauthorized = AuthenticationEntryPoint { _, response, _ -> response.unauthorized() }
    private val forbidden = AccessDeniedHandler { _, response, _ -> response.problem(ErrorCode.INSUFFICIENT_ROLE) }

    private fun HttpServletResponse.unauthorized() {
        setHeader("WWW-Authenticate", "Bearer")
        problem(ErrorCode.AUTHENTICATION_REQUIRED, ErrorSource(header = "Authorization"))
    }

    private fun HttpServletResponse.problem(code: ErrorCode, source: ErrorSource? = null) {
        status = code.httpStatus
        contentType = JSON_API_MEDIA_TYPE
        setHeader("Cache-Control", "no-store")
        setHeader("Vary", "Accept")
        outputStream.write(ApiErrors.body(listOf(Problem(code, source)), getHeader("X-Request-Id")).toByteArray())
    }
}

internal fun Jwt.recordingRoles(): List<String> =
    if (isUploadGrant()) emptyList()
    else (claims["roles"] as? List<*>).orEmpty().filterIsInstance<String>().filter { it == "CONTRIBUTOR" || it == "SPECIALIST" }

/** Audience of the token identity gives a freed phone: it may only send recordings made before [uploadCutoff]. */
internal const val UPLOAD_AUDIENCE = "nahuatl-corpus-uploads"
internal const val UPLOAD_GRANT = "UPLOAD_GRANT"

internal fun Jwt.isUploadGrant(): Boolean = audience.orEmpty().contains(UPLOAD_AUDIENCE)

/** When the phone was freed; null for an ordinary token or a malformed grant. */
internal fun Jwt.uploadCutoff(): Instant? =
    if (!isUploadGrant()) null
    else (claims["recorded_before"] as? Number)?.toLong()?.takeIf { it > 0 }?.let(Instant::ofEpochSecond)
