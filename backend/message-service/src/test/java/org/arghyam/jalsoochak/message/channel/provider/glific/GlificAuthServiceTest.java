package org.arghyam.jalsoochak.message.channel.provider.glific;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/** What a failed Glific login logs. The login and refresh flows are covered by {@link GlificGraphQLClientTest}. */
class GlificAuthServiceTest {

    private static final String AUTH_PATH = "/api/v1/session";

    private final Logger logger = (Logger) LoggerFactory.getLogger(GlificAuthService.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private WireMockServer wireMockServer;
    private GlificAuthService authService;

    @BeforeEach
    void setUp() {
        wireMockServer = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wireMockServer.start();
        authService = new GlificAuthService(WebClient.builder(), settings());
        ReflectionTestUtils.setField(authService, "authUrl", wireMockServer.baseUrl() + AUTH_PATH);
        ReflectionTestUtils.setField(authService, "username", "marker-username");
        ReflectionTestUtils.setField(authService, "password", "marker-password");
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        wireMockServer.stop();
    }

    /** The exception's own message is only "200 OK from POST ..."; the reason is in its cause. */
    @Test
    void failedLoginLogsTheCause() {
        stubLogin("text/html", "<html>Maintenance</html>");

        authService.login();

        assertThat(loginFailure()).contains("Content type 'text/html' not supported");
    }

    @Test
    void failedLoginNeverLogsCredentialsOrTokens() {
        stubLogin("application/json", "{\"data\":{\"access_token\":\"marker-token\",\"renewal_token\":");

        authService.login();

        assertThat(loginFailure())
                .contains("Unexpected end-of-input")
                .doesNotContain("marker-");
    }

    private void stubLogin(String contentType, String body) {
        wireMockServer.stubFor(post(urlEqualTo(AUTH_PATH))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", contentType).withBody(body)));
    }

    /** The one ERROR line, with its stack trace. */
    private String loginFailure() {
        List<ILoggingEvent> errors = appender.list.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .toList();
        assertThat(errors).hasSize(1);
        ILoggingEvent error = errors.get(0);
        assertThat(error.getThrowableProxy()).as("logged throwable").isNotNull();
        return error.getFormattedMessage() + "\n" + ThrowableProxyUtil.asString(error.getThrowableProxy());
    }

    private static GlificWhatsAppSettings settings() {
        return new GlificWhatsAppSettings(
                new GlificWhatsAppSettings.DryRun(false, false, false, false, false),
                new GlificWhatsAppSettings.Templates(null, null, null, null, null, null, null, null, null, null, null),
                new GlificWhatsAppSettings.Flows(null, null),
                new GlificWhatsAppSettings.Media(null, null, null, null, null, null),
                null,
                null,
                null);
    }
}
