package mx.edu.orizaba.nahuatlcorpus.recording.config

import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.util.UUID
import java.security.MessageDigest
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
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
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
import org.springframework.security.web.access.intercept.AuthorizationFilter
import org.springframework.security.web.access.AccessDeniedHandler
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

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
                if (jwt.expiresAt != null && jwt.audience.orEmpty().contains("nahuatl-corpus") &&
                    jwt.subject?.let { UserId.parse(it).getOrNull() } != null
                ) OAuth2TokenValidatorResult.success()
                else OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token"))
            },
        ))
        return decoder
    }

    @Bean
    @Order(1)
    fun feedChain(http: HttpSecurity, @Value("\${recording.feed.token:}") token: String): SecurityFilterChain {
        val expected = token.takeIf { it.isNotBlank() }?.let(::digest)
        val bearer = Regex("Bearer ([A-Za-z0-9._~+/=-]+)", RegexOption.IGNORE_CASE)
        val authenticate = object : OncePerRequestFilter() {
            override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
                val headers = request.getHeaders("Authorization")
                val header = if (headers.hasMoreElements()) headers.nextElement() else null
                val supplied = header?.let { bearer.matchEntire(it)?.groupValues?.get(1) }
                if (expected == null || supplied == null || headers.hasMoreElements() ||
                    !MessageDigest.isEqual(expected, digest(supplied))
                ) {
                    response.unauthorized()
                    return
                }
                chain.doFilter(request, response)
            }
        }
        return http.securityMatcher("/internal/**")
            .csrf { it.disable() }
            .requestCache { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .addFilterBefore(authenticate, AuthorizationFilter::class.java)
            .authorizeHttpRequests {
                it.requestMatchers(HttpMethod.GET, "/internal/v1/events").permitAll().anyRequest().denyAll()
            }
            .exceptionHandling { it.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden) }
            .build()
    }

    @Bean
    @Order(2)
    fun recordingChain(http: HttpSecurity): SecurityFilterChain {
        val converter = JwtAuthenticationConverter()
        converter.setJwtGrantedAuthoritiesConverter { jwt ->
            jwt.recordingRoles().map { SimpleGrantedAuthority("ROLE_$it") }
        }
        return http
            .authorizeHttpRequests { rules ->
                rules.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll()
                    .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/catalog/**", "/api/v1/contributions/{id}",
                        "/api/v1/contributions/{id}/takes/{n}/audio").hasAnyRole("CONTRIBUTOR", "SPECIALIST")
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

    private fun digest(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())

    private fun HttpServletResponse.problem(code: ErrorCode, source: ErrorSource? = null) {
        status = code.httpStatus
        contentType = JSON_API_MEDIA_TYPE
        setHeader("Cache-Control", "no-store")
        setHeader("Vary", "Accept")
        outputStream.write(ApiErrors.body(listOf(Problem(code, source)), getHeader("X-Request-Id")).toByteArray())
    }
}

internal fun Jwt.recordingRoles(): List<String> =
    (claims["roles"] as? List<*>).orEmpty().filterIsInstance<String>().filter { it == "CONTRIBUTOR" || it == "SPECIALIST" }

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestIdFilter : OncePerRequestFilter() {
    private val idPattern = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val correlation = request.getHeader("X-Request-Id")?.takeIf(idPattern::matches) ?: UUID.randomUUID().toString()
        response.setHeader("X-Request-Id", correlation)
        chain.doFilter(request, response)
    }
}
