package org.arghyam.jalsoochak.user.auth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.user.repository.UserUploadRepository;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class UploadAuthService {

    private static final String REQUIRED_UPLOAD_ROLE = "STATE_ADMIN";
    private static final String REQUIRED_SUPER_UPLOAD_ROLE = "SUPER_STATE_ADMIN";
    private static final String TENANT_CLAIM = "tenant_state_code";
    private static final String SCHEMA_PREFIX = "tenant_";

    private final JwtTokenValidator jwtTokenValidator;
    private final UserUploadRepository userUploadRepository;

    public int requireStateAdminUserId(String schemaName, String authorizationHeader) {
        Jwt jwt = requireJwt(authorizationHeader);
        requireStateAdminRole(jwt);
        requireCallerTenant(schemaName, jwt);
        int userId = requireUserId(schemaName, jwt);
        return userId;
    }

    /**
     * The schema comes from the caller-supplied X-Tenant-Code header, so it is only trusted once it
     * matches the token's {@code tenant_state_code} claim. Both upload roles carry that claim.
     */
    private void requireCallerTenant(String schemaName, Jwt jwt) {
        String callerTenantCode = jwt.getClaimAsString(TENANT_CLAIM);
        if (callerTenantCode == null || callerTenantCode.isBlank()) {
            log.warn("Upload to schema '{}' denied: {} claim absent from JWT", schemaName, TENANT_CLAIM);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to upload for this tenant");
        }
        String callerSchema = SCHEMA_PREFIX + callerTenantCode.trim().toLowerCase(Locale.ROOT);
        if (!callerSchema.equals(schemaName)) {
            log.warn("Upload to schema '{}' denied: caller has {}='{}'", schemaName, TENANT_CLAIM, callerTenantCode);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized to upload for this tenant");
        }
    }

    private void requireStateAdminRole(Jwt jwt) {
        if (!hasRole(jwt, REQUIRED_UPLOAD_ROLE) && !hasRole(jwt, REQUIRED_SUPER_UPLOAD_ROLE)) {
            throw new ResponseStatusException(
                    HttpStatus.FORBIDDEN,
                    "Only " + REQUIRED_UPLOAD_ROLE + " or " + REQUIRED_SUPER_UPLOAD_ROLE + " can upload pump operators"
            );
        }
    }

    @SuppressWarnings("unchecked")
    private boolean hasRole(Jwt jwt, String role) {
        // Realm roles: realm_access.roles
        Map<String, Object> realmAccess = jwt.getClaim("realm_access");
        if (realmAccess != null) {
            Object rolesObj = realmAccess.get("roles");
            if (rolesObj instanceof List<?> roles) {
                for (Object r : roles) {
                    if (r instanceof String s && s.equals(role)) {
                        return true;
                    }
                }
            }
        }

        // Client roles: resource_access.<client>.roles (search all clients to avoid config dependency here)
        Map<String, Object> resourceAccess = jwt.getClaim("resource_access");
        if (resourceAccess != null) {
            for (Object clientBlock : resourceAccess.values()) {
                if (clientBlock instanceof Map<?, ?> clientMap) {
                    Object rolesObj = clientMap.get("roles");
                    if (rolesObj instanceof List<?> roles) {
                        for (Object r : roles) {
                            if (r instanceof String s && s.equals(role)) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    private int requireUserId(String schemaName, Jwt jwt) {
        // The subject is the only identity claim guaranteed to survive: user_table.uuid is
        // overwritten with the Keycloak UUID at provisioning, so any bearer of a token matches on it.
        Integer userId = userUploadRepository.findUserIdByUuid(schemaName, jwt.getSubject());

        if (userId == null) {
            // Rows whose uuid predates Keycloak provisioning still match on the legacy email/phone identity.
            String email = jwt.getClaimAsString("email");
            String username = jwt.getClaimAsString("preferred_username");
            userId = userUploadRepository.findUserIdByEmailOrPhone(
                    schemaName,
                    email != null ? email.trim() : null,
                    username != null ? username.trim() : null
            );
        }

        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User not found for token");
        }
        return userId;
    }

    private Jwt requireJwt(String authorizationHeader) {
        String token = extractBearerToken(authorizationHeader);
        try {
            return jwtTokenValidator.decodeAndValidate(token);
        } catch (JwtException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired token");
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, ex.getMessage());
        }
    }

    private static String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing Authorization header");
        }

        String trimmed = authorizationHeader.trim();
        if (trimmed.length() < 7 || !trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authorization header must be: Bearer <token>");
        }

        String token = trimmed.substring(7).trim();
        if (token.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing bearer token");
        }
        return token;
    }
}
