package org.arghyam.jalsoochak.user.controller.bulk;

import org.arghyam.jalsoochak.user.config.JwtAuthConverter;
import org.arghyam.jalsoochak.user.config.SecurityConfig;
import org.arghyam.jalsoochak.user.config.properties.AppProperties;
import org.arghyam.jalsoochak.user.dto.response.PumpOperatorUploadResponseDTO;
import org.arghyam.jalsoochak.user.service.PumpOperatorUploadService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The real security chain in front of the uploads; the role and tenant checks are in UploadAuthServiceTest. */
@WebMvcTest(BulkUploadController.class)
@Import({SecurityConfig.class, JwtAuthConverter.class})
@TestPropertySource(properties = "cors.allowed-origins=http://localhost")
@DisplayName("BulkUploadController Security Tests")
class BulkUploadControllerSecurityTest {

    private static final String PUMP_OPERATORS = "/api/v1/state-admin/pump-operators/upload";
    private static final String USER_SCHEME_MAPPINGS = "/api/v1/state-admin/user-scheme-mappings/upload";
    private static final MockMultipartFile FILE =
            new MockMultipartFile("file", "upload.csv", MediaType.TEXT_PLAIN_VALUE, "header\nrow1".getBytes());

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AppProperties appProperties;

    @MockBean
    private JwtDecoder jwtDecoder;

    @MockBean
    private PumpOperatorUploadService pumpOperatorUploadService;

    @ParameterizedTest
    @ValueSource(strings = {PUMP_OPERATORS, USER_SCHEME_MAPPINGS})
    @DisplayName("returns 401 before the controller runs when the decoder rejects the token")
    void rejectedToken_returns401(String path) throws Exception {
        when(jwtDecoder.decode("bad-token")).thenThrow(new BadJwtException("Signed JWT rejected"));

        mockMvc.perform(multipart(path).file(FILE).header(HttpHeaders.AUTHORIZATION, "Bearer bad-token"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(pumpOperatorUploadService);
    }

    @ParameterizedTest
    @ValueSource(strings = {PUMP_OPERATORS, USER_SCHEME_MAPPINGS})
    @DisplayName("returns 401 before the controller runs when there is no bearer token")
    void noToken_returns401(String path) throws Exception {
        mockMvc.perform(multipart(path).file(FILE)).andExpect(status().isUnauthorized());
        mockMvc.perform(multipart(path).file(FILE).header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(pumpOperatorUploadService);
    }

    @ParameterizedTest
    @ValueSource(strings = {PUMP_OPERATORS, USER_SCHEME_MAPPINGS})
    @DisplayName("passes a request with an accepted token, and its header, to the service")
    void acceptedToken_reachesTheService(String path) throws Exception {
        when(jwtDecoder.decode("good-token")).thenReturn(
                Jwt.withTokenValue("good-token").header("alg", "RS256").subject("kc-uuid-1").build());
        PumpOperatorUploadResponseDTO response = PumpOperatorUploadResponseDTO.builder().uploadedRows(1).build();
        when(pumpOperatorUploadService.uploadPumpOperatorMappings(any(), eq("Bearer good-token"))).thenReturn(response);
        when(pumpOperatorUploadService.uploadUserSchemeMappings(any(), eq("Bearer good-token"))).thenReturn(response);

        mockMvc.perform(multipart(path).file(FILE).header(HttpHeaders.AUTHORIZATION, "Bearer good-token"))
                .andExpect(status().isOk());
    }
}
