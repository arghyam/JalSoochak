package org.arghyam.jalsoochak.user.auth;

import org.arghyam.jalsoochak.user.repository.UserUploadRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@ExtendWith(MockitoExtension.class)
@DisplayName("UploadAuthService")
class UploadAuthServiceTest {

    @Mock private JwtTokenValidator jwtTokenValidator;
    @Mock private UserUploadRepository userUploadRepository;

    private UploadAuthService service;

    @BeforeEach
    void setUp() {
        service = new UploadAuthService(jwtTokenValidator, userUploadRepository);
    }

    // ── bearer token extraction ───────────────────────────────────────────────

    @Nested
    @DisplayName("extractBearerToken (via requireJwt)")
    class ExtractBearerToken {

        @Test
        @DisplayName("throws UNAUTHORIZED when Authorization header is null")
        void nullHeader() {
            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", null))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(UNAUTHORIZED));
        }

        @Test
        @DisplayName("throws UNAUTHORIZED when Authorization header is blank")
        void blankHeader() {
            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "   "))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(UNAUTHORIZED));
        }

        @Test
        @DisplayName("throws UNAUTHORIZED when header does not start with 'Bearer '")
        void noBearerPrefix() {
            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Basic abc123"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(UNAUTHORIZED));
        }

        @Test
        @DisplayName("throws UNAUTHORIZED when token after 'Bearer ' is blank")
        void emptyTokenAfterBearer() {
            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer   "))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(UNAUTHORIZED));
        }

        @Test
        @DisplayName("throws UNAUTHORIZED when JwtTokenValidator throws JwtException")
        void jwtValidationFails() {
            when(jwtTokenValidator.decodeAndValidate("bad-token")).thenThrow(new JwtException("expired"));

            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer bad-token"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(UNAUTHORIZED));
        }

        @Test
        @DisplayName("throws INTERNAL_SERVER_ERROR when JwtTokenValidator throws IllegalStateException")
        void jwtValidatorIllegalState() {
            when(jwtTokenValidator.decodeAndValidate("bad-token"))
                    .thenThrow(new IllegalStateException("key init failed"));

            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer bad-token"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(INTERNAL_SERVER_ERROR));
        }
    }

    // ── role checking ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("role checking")
    class RoleChecking {

        @Test
        @DisplayName("throws FORBIDDEN when JWT has no STATE_ADMIN role")
        void missingRole() {
            Jwt jwt = Jwt.withTokenValue("token")
                    .header("alg", "RS256")
                    .claim("email", "user@x.com")
                    .claim("realm_access", Map.of("roles", List.of("PUMP_OPERATOR")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token")).thenReturn(jwt);

            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer token"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(FORBIDDEN));
        }

        @Test
        @DisplayName("accepts STATE_ADMIN role from realm_access.roles")
        void roleInRealmAccess() {
            Jwt jwt = Jwt.withTokenValue("token")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .claim("email", "admin@mp.gov")
                    .claim("realm_access", Map.of("roles", List.of("STATE_ADMIN")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", null)).thenReturn(null);
            when(userUploadRepository.findUserIdByEmailOrPhone("tenant_mp", "admin@mp.gov", null))
                    .thenReturn(42);

            int userId = service.requireStateAdminUserId("tenant_mp", "Bearer token");
            assertThat(userId).isEqualTo(42);
        }

        @Test
        @DisplayName("accepts STATE_ADMIN role from resource_access client roles")
        void roleInResourceAccess() {
            Jwt jwt = Jwt.withTokenValue("token2")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .claim("email", "cadmin@mp.gov")
                    .claim("resource_access", Map.of(
                            "my-client", Map.of("roles", List.of("STATE_ADMIN"))
                    ))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token2")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", null)).thenReturn(null);
            when(userUploadRepository.findUserIdByEmailOrPhone("tenant_mp", "cadmin@mp.gov", null))
                    .thenReturn(7);

            int userId = service.requireStateAdminUserId("tenant_mp", "Bearer token2");
            assertThat(userId).isEqualTo(7);
        }

        @Test
        @DisplayName("throws FORBIDDEN when realm_access exists but roles list is empty")
        void emptyRolesList() {
            Jwt jwt = Jwt.withTokenValue("token3")
                    .header("alg", "RS256")
                    .claim("email", "empty@mp.gov")
                    .claim("realm_access", Map.of("roles", List.of()))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token3")).thenReturn(jwt);

            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer token3"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(FORBIDDEN));
        }
    }

    // ── tenant scoping ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("tenant scoping")
    class TenantScoping {

        private Jwt uploaderToken(String role, String tenantStateCode) {
            Jwt.Builder builder = Jwt.withTokenValue("scoped-token")
                    .header("alg", "RS256")
                    .subject("kc-uuid-scoped")
                    .claim("realm_access", Map.of("roles", List.of(role)))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300));
            if (tenantStateCode != null) {
                builder.claim("tenant_state_code", tenantStateCode);
            }
            return builder.build();
        }

        private void assertForbiddenWithoutLookup(Jwt jwt) {
            when(jwtTokenValidator.decodeAndValidate("scoped-token")).thenReturn(jwt);

            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer scoped-token"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(FORBIDDEN));
            verifyNoInteractions(userUploadRepository);
        }

        @Test
        @DisplayName("throws FORBIDDEN when the STATE_ADMIN token belongs to another tenant")
        void otherTenantStateAdmin() {
            assertForbiddenWithoutLookup(uploaderToken("STATE_ADMIN", "TR"));
        }

        @Test
        @DisplayName("throws FORBIDDEN when the token has no tenant_state_code claim")
        void missingTenantClaim() {
            assertForbiddenWithoutLookup(uploaderToken("STATE_ADMIN", null));
        }

        @Test
        @DisplayName("throws FORBIDDEN when the SUPER_STATE_ADMIN token belongs to another tenant")
        void otherTenantSuperStateAdmin() {
            assertForbiddenWithoutLookup(uploaderToken("SUPER_STATE_ADMIN", "TR"));
        }

        @Test
        @DisplayName("matches the tenant_state_code claim case-insensitively")
        void claimMatchedCaseInsensitively() {
            when(jwtTokenValidator.decodeAndValidate("scoped-token")).thenReturn(uploaderToken("STATE_ADMIN", "mp"));
            when(userUploadRepository.findUserIdByUuid("tenant_mp", "kc-uuid-scoped")).thenReturn(11);

            assertThat(service.requireStateAdminUserId("tenant_mp", "Bearer scoped-token")).isEqualTo(11);
        }
    }

    // ── user identity extraction ──────────────────────────────────────────────

    @Nested
    @DisplayName("user identity extraction")
    class UserIdentity {

        @Test
        @DisplayName("resolves the user id from the subject when no PII claims are present")
        void resolvesFromSubject() {
            Jwt jwt = Jwt.withTokenValue("token7")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .subject("kc-uuid-1")
                    .claim("realm_access", Map.of("roles", List.of("STATE_ADMIN")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token7")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", "kc-uuid-1")).thenReturn(77);

            assertThat(service.requireStateAdminUserId("tenant_mp", "Bearer token7")).isEqualTo(77);
            verify(userUploadRepository, never()).findUserIdByEmailOrPhone(any(), any(), any());
        }

        @Test
        @DisplayName("prefers the subject over the legacy email identity")
        void subjectWinsOverEmail() {
            Jwt jwt = Jwt.withTokenValue("token8")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .subject("kc-uuid-2")
                    .claim("email", "admin@mp.gov")
                    .claim("realm_access", Map.of("roles", List.of("STATE_ADMIN")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token8")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", "kc-uuid-2")).thenReturn(88);

            assertThat(service.requireStateAdminUserId("tenant_mp", "Bearer token8")).isEqualTo(88);
            verify(userUploadRepository, never()).findUserIdByEmailOrPhone(any(), any(), any());
        }

        @Test
        @DisplayName("falls back to the legacy email identity when the subject does not resolve")
        void fallsBackToEmailWhenSubjectUnresolved() {
            Jwt jwt = Jwt.withTokenValue("token9")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .subject("kc-uuid-unknown")
                    .claim("email", "legacy@mp.gov")
                    .claim("realm_access", Map.of("roles", List.of("STATE_ADMIN")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token9")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", "kc-uuid-unknown")).thenReturn(null);
            when(userUploadRepository.findUserIdByEmailOrPhone("tenant_mp", "legacy@mp.gov", null)).thenReturn(99);

            assertThat(service.requireStateAdminUserId("tenant_mp", "Bearer token9")).isEqualTo(99);
        }

        @Test
        @DisplayName("throws UNAUTHORIZED when email is null and preferred_username is null")
        void noIdentityClaims() {
            Jwt jwt = Jwt.withTokenValue("token4")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .claim("realm_access", Map.of("roles", List.of("STATE_ADMIN")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token4")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", null)).thenReturn(null);
            when(userUploadRepository.findUserIdByEmailOrPhone("tenant_mp", null, null)).thenReturn(null);

            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer token4"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(UNAUTHORIZED));
        }

        @Test
        @DisplayName("throws UNAUTHORIZED when user not found in repository")
        void userNotFound() {
            Jwt jwt = Jwt.withTokenValue("token5")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .claim("email", "ghost@mp.gov")
                    .claim("realm_access", Map.of("roles", List.of("STATE_ADMIN")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token5")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", null)).thenReturn(null);
            when(userUploadRepository.findUserIdByEmailOrPhone("tenant_mp", "ghost@mp.gov", null))
                    .thenReturn(null);

            assertThatThrownBy(() -> service.requireStateAdminUserId("tenant_mp", "Bearer token5"))
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(UNAUTHORIZED));
        }

        @Test
        @DisplayName("falls back to preferred_username when email claim is absent")
        void usesPreferredUsername() {
            Jwt jwt = Jwt.withTokenValue("token6")
                    .header("alg", "RS256")
                    .claim("tenant_state_code", "MP")
                    .claim("preferred_username", "adminuser")
                    .claim("realm_access", Map.of("roles", List.of("STATE_ADMIN")))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
            when(jwtTokenValidator.decodeAndValidate("token6")).thenReturn(jwt);
            when(userUploadRepository.findUserIdByUuid("tenant_mp", null)).thenReturn(null);
            when(userUploadRepository.findUserIdByEmailOrPhone("tenant_mp", null, "adminuser"))
                    .thenReturn(55);

            int userId = service.requireStateAdminUserId("tenant_mp", "Bearer token6");
            assertThat(userId).isEqualTo(55);
        }
    }
}
