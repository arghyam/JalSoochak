package org.arghyam.jalsoochak.apigateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

import java.util.Arrays;
import java.util.stream.Stream;

/**
 * Authorization rules for traffic entering through the gateway.
 *
 * <p>Every rule here mirrors the owning service's own SecurityConfig. That is not redundancy: a JWT
 * gate at the gateway on an endpoint the service publishes without one rejects callers that have no
 * token to send at all — chatbot webhooks (X-Webhook-Token), vendor reading ingestion (X-Api-Key),
 * and the public dashboards and branding the login screen loads before anyone has signed in. When a
 * service's public list changes, this one has to change with it.
 *
 * <p>Each backend is reachable two ways — flat ({@code /api/v1/…}) and service-prefixed
 * ({@code /user/api/v1/…}, stripped by the route) — so every rule is registered for both forms.
 */
@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    /** user-service: mirrors its permitAll list, minus paths no route reaches. */
    private static final String[] USER_SERVICE_PUBLIC = {
            "/api/v1/auth/login",
            "/api/v1/auth/refresh",
            "/api/v1/auth/logout",
            "/api/v1/auth/invites",
            "/api/v1/auth/invites/activate",
            "/api/v1/auth/forgot-password",
            "/api/v1/auth/reset-password",
            "/api/v1/auth/staff/otp",
            "/api/v1/auth/staff/otp/verify",
            // Authorized by UploadAuthService, which validates the JWT itself rather than through
            // the JwtDecoder (that would need network access to Keycloak).
            "/api/v1/state-admin/pump-operators/upload",
            "/api/v1/state-admin/user-scheme-mappings/upload"
    };

    /**
     * user-service publishes exactly these three to the anonymous village dashboard, and only as GET.
     * Every other operator route — the sequential-id detail route included — and the staff directory
     * need a JWT.
     */
    private static final String[] USER_SERVICE_PUBLIC_READS = {
            "/api/v1/pumpoperator/pump-operators/by-uuid/*",
            "/api/v1/pumpoperator/pump-operators/by-scheme",
            "/api/v1/pumpoperator/pump-operators/by-scheme/reading-compliance"
    };

    /** tenant-service publishes these as GET only: branding and locations for the login screen. */
    private static final String[] TENANT_SERVICE_PUBLIC_READS = {
            "/api/v1/tenants",
            "/api/v1/tenants/*/config/public",
            "/api/v1/tenants/*/logo",
            "/api/v1/tenants/*/location-hierarchy/*",
            "/api/v1/tenants/*/locations/*"
    };

    /**
     * telemetry-service's SO/SDO reading corrections, authenticated by the officer's own JWT. The
     * service checks the role and the scheme mapping; the gateway only refuses a missing or invalid
     * token. Registered ahead of {@link #TELEMETRY_SERVICE_PUBLIC}, which also matches it.
     */
    private static final String[] TELEMETRY_SERVICE_STAFF = {"/api/v1/telemetry/staff/**"};

    /**
     * Every other telemetry-service route authenticates with its own credential instead —
     * X-Webhook-Token on the 26 chatbot webhooks (WebhookRoutes), X-Api-Key on the vendor ingestion
     * routes (TelemetryApiKeyAuthFilter). Neither credential is a JWT, so a bearer-token gate here
     * would reject all of it and protect nothing that is not already protected upstream.
     */
    private static final String[] TELEMETRY_SERVICE_PUBLIC = {"/api/v1/telemetry/**"};

    /** scheme-service's public scheme lookups. */
    private static final String[] SCHEME_SERVICE_PUBLIC = {"/api/v1/public/**"};

    /**
     * message-service's welcome trigger, called by the chatbot flow, and the endpoint messaging providers
     * push delivery reports to — authenticated there by each provider's signature or shared token.
     */
    private static final String[] MESSAGE_SERVICE_PUBLIC = {
            "/api/v1/message/trigger-welcome-message",
            "/api/v1/message/delivery-receipts/**"};

    /**
     * analytics-service publishes its dashboards anonymously, GET only, and narrows that further to its
     * own list of public endpoints. The list lives in the service so it has a single home.
     */
    private static final String[] ANALYTICS_SERVICE_PUBLIC = {"/api/v1/analytics/**"};

    /**
     * The gateway's own health and the aggregated Swagger UI. anomaly-service is absent on purpose:
     * it ships no springdoc dependency, so it has no /v3/api-docs to aggregate.
     */
    private static final String[] GATEWAY_PUBLIC = {
            "/actuator/health",
            "/actuator/info",
            "/swagger-ui.html",
            "/swagger-ui/**",
            "/webjars/swagger-ui/**",
            "/v3/api-docs/**",
            "/user/v3/api-docs/**",
            "/tenant/v3/api-docs/**",
            "/telemetry/v3/api-docs/**",
            "/message/v3/api-docs/**",
            "/scheme/v3/api-docs/**",
            "/analytics/v3/api-docs/**"
    };

    /**
     * Each service's actuator, reached through its {@code /<service>} route alias. Denied to every
     * caller, token or not: monitoring scrapes the services directly, and nothing outside the
     * cluster needs a service's internals. The gateway's own {@code /actuator/**} is not matched.
     */
    private static final PathPattern SERVICE_ACTUATORS = PathPatternParser.defaultInstance.parse("/*/actuator/**");

    /**
     * Matches {@link #SERVICE_ACTUATORS} against the path as the routes' StripPrefix rebuilds it — the
     * same tokenizing, which drops empty segments — so {@code /user//actuator/health}, which the plain
     * pattern misses but StripPrefix forwards as {@code /actuator/health}, is denied too.
     */
    private static Mono<MatchResult> serviceActuator(ServerWebExchange exchange) {
        String[] segments = StringUtils.tokenizeToStringArray(exchange.getRequest().getURI().getRawPath(), "/");
        PathContainer path = PathContainer.parsePath("/" + String.join("/", segments));
        return SERVICE_ACTUATORS.matches(path) ? MatchResult.match() : MatchResult.notMatch();
    }

    @Bean
    public SecurityWebFilterChain securityWebFilterChain(ServerHttpSecurity http) {
        http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .authorizeExchange(auth -> auth
                        .matchers(SecurityConfig::serviceActuator).denyAll()
                        .pathMatchers(bothForms("/user", USER_SERVICE_PUBLIC)).permitAll()
                        .pathMatchers(HttpMethod.GET, bothForms("/user", USER_SERVICE_PUBLIC_READS)).permitAll()
                        .pathMatchers(bothForms("/telemetry", TELEMETRY_SERVICE_STAFF)).authenticated()
                        .pathMatchers(bothForms("/telemetry", TELEMETRY_SERVICE_PUBLIC)).permitAll()
                        .pathMatchers(bothForms("/scheme", SCHEME_SERVICE_PUBLIC)).permitAll()
                        .pathMatchers(bothForms("/message", MESSAGE_SERVICE_PUBLIC)).permitAll()
                        .pathMatchers(HttpMethod.GET, bothForms("/tenant", TENANT_SERVICE_PUBLIC_READS)).permitAll()
                        .pathMatchers(HttpMethod.GET, bothForms("/analytics", ANALYTICS_SERVICE_PUBLIC)).permitAll()
                        .pathMatchers(GATEWAY_PUBLIC).permitAll()
                        // Anything a service does not publish itself needs a valid JWT.
                        .anyExchange().authenticated()
                )
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(Customizer.withDefaults()));

        return http.build();
    }

    /** Expands each flat path into itself plus its {@code /<service>}-prefixed route alias. */
    private static String[] bothForms(String servicePrefix, String... paths) {
        return Stream.concat(Arrays.stream(paths), Arrays.stream(paths).map(path -> servicePrefix + path))
                .toArray(String[]::new);
    }
}
