package org.arghyam.jalsoochak.message.config;

import org.arghyam.jalsoochak.message.ledger.NotificationLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
    private NotificationLedger ledger;

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/v1/message/notifications",
            "/api/v1/message/events",
            "/api/v1/message/trigger-welcome-message"})
    void removedEndpointsAreGoneEvenForAnAuthenticatedCaller(String path) throws Exception {
        mockMvc.perform(post(path).with(jwt()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void theWelcomeTriggerPathIsNoLongerOpenToAnonymousCallers() throws Exception {
        mockMvc.perform(post("/api/v1/message/trigger-welcome-message")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void deliveryReceiptsStayOpenToProviders() throws Exception {
        // No adapter is registered in this slice, so a request that reaches the controller gets its own 404.
        mockMvc.perform(post("/api/v1/message/delivery-receipts/sendgrid").content("[]"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("unknown provider"));
    }
}
