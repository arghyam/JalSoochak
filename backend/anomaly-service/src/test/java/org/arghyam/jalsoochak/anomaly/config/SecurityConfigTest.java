package org.arghyam.jalsoochak.anomaly.config;

import org.arghyam.jalsoochak.anomaly.service.BusinessService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The HTTP surface {@link SecurityConfig} exposes: every controller in the service behind the real filter
 * chain, with no database.
 */
@WebMvcTest
@Import(SecurityConfig.class)
class SecurityConfigTest {

    @Autowired
    private MockMvc mockMvc;

    /** Satisfies the resource server; {@code jwt()} authenticates without decoding anything. */
    @MockBean
    private JwtDecoder jwtDecoder;

    @MockBean
    private BusinessService businessService;

    @Test
    void thePublishEndpointIsGoneEvenForAnAuthenticatedCaller() throws Exception {
        mockMvc.perform(post("/api/v1/publish").with(jwt()).contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isNotFound());
    }

    @Test
    void anomaliesStayAvailableToAnAuthenticatedCaller() throws Exception {
        mockMvc.perform(get("/api/v1/anomalies").with(jwt()))
                .andExpect(status().isOk());
    }

    @Test
    void anomaliesStayClosedToAnonymousCallers() throws Exception {
        mockMvc.perform(get("/api/v1/anomalies"))
                .andExpect(status().isUnauthorized());
    }
}
