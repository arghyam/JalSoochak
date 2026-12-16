package org.arghyam.jalsoochak.message.config;

import org.arghyam.jalsoochak.message.channel.provider.EmailSender;
import org.arghyam.jalsoochak.message.channel.provider.SendGridMailSender;
import org.arghyam.jalsoochak.message.channel.provider.SendGridSettings;
import org.arghyam.jalsoochak.message.channel.provider.SmsCountrySender;
import org.arghyam.jalsoochak.message.channel.provider.SmsCountrySettings;
import org.arghyam.jalsoochak.message.channel.provider.SmsSender;
import org.arghyam.jalsoochak.message.channel.provider.SmtpMailSender;
import org.arghyam.jalsoochak.message.channel.provider.SmtpSettings;
import org.arghyam.jalsoochak.message.dto.SmsProviderSettings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;

/**
 * The system default senders — the ones the platform's own accounts send through.
 *
 * <p>PER-TENANT-PROVIDERS: {@code SendGridMailSender}, {@code SmtpMailSender} and
 * {@code SmsCountrySender} used to be {@code @Component}s carrying these
 * {@code @ConditionalOnProperty} annotations themselves. They are plain classes now, so that
 * several accounts can coexist (O2-2), and the conditions move here unchanged:
 * {@code notification.mail.provider} and {@code notification.sms.provider} still select the
 * adapter, they just now mean "the system default provider" rather than "the only provider"
 * (O2-4). A provider name neither condition matches still leaves no bean and still stops the
 * context, exactly as it did.
 *
 * <p>These beans are what every send used before the feature existed and still use when the flag
 * is off, when the event carries no tenant, when the tenant has no settings, and when its settings
 * cannot be built (O2-9) — so they are what makes the feature behaviour-neutral until a state
 * configures itself. Their fail-fast checks are therefore the adapters' former constructor checks,
 * kept verbatim and still running at context startup.
 *
 * <p>Replaces {@code MailConfig} and {@code SmsConfig}, whose
 * {@code @EnableConfigurationProperties} they fold in, so that the platform's own accounts are
 * assembled in one file.
 */
@Configuration
@EnableConfigurationProperties({MailProperties.class, SmsCountryProperties.class})
public class SystemDefaultProviders {

    /**
     * @throws IllegalStateException if the SendGrid block, its API key or its templates are
     *         missing — the three checks the former {@code SendGridMailSender} constructor made,
     *         with their messages unchanged — or if {@code notification.mail.from-address} is blank
     *         (see {@link #requireFromAddress})
     */
    @Bean
    @ConditionalOnProperty(name = "notification.mail.provider", havingValue = "sendgrid", matchIfMissing = true)
    public EmailSender systemDefaultSendGridSender(MailProperties mailProperties,
            WebClient.Builder webClientBuilder,
            @Value("${notifications.email.status-lookup.enabled:false}") boolean statusLookupEnabled,
            @Value("${notifications.email.send-timeout:30s}") Duration sendTimeout) {
        MailProperties.SendGrid sendgrid = mailProperties.sendgrid();
        if (sendgrid == null) {
            throw new IllegalStateException(
                    "Missing SendGrid configuration: notification.mail.sendgrid must be configured when provider=sendgrid");
        }
        if (sendgrid.apiKey() == null || sendgrid.apiKey().isBlank()) {
            throw new IllegalStateException(
                    "Missing SendGrid API key: set SENDGRID_API_KEY environment variable when provider=sendgrid");
        }
        MailProperties.Templates templates = sendgrid.templates();
        if (templates == null) {
            throw new IllegalStateException(
                    "Missing SendGrid templates: notification.mail.sendgrid.templates must be configured when provider=sendgrid");
        }
        requireFromAddress(mailProperties);
        SendGridSettings settings = new SendGridSettings(
                sendgrid.apiUrl(),
                sendgrid.apiKey(),
                mailProperties.fromAddress(),
                mailProperties.fromName(),
                mailProperties.logoImageUrl(),
                new SendGridSettings.Templates(
                        templates.passwordReset(),
                        templates.reinvitation(),
                        templates.defaultInvitation(),
                        templates.superUserInvitation(),
                        templates.stateAdminInvitation()));
        return new SendGridMailSender(settings, webClientBuilder, statusLookupEnabled, sendTimeout);
    }

    /** As the bean method, with the delivery-status lookup off and the default send timeout. */
    public EmailSender systemDefaultSendGridSender(MailProperties mailProperties,
            WebClient.Builder webClientBuilder) {
        return systemDefaultSendGridSender(mailProperties, webClientBuilder, false,
                SendGridMailSender.DEFAULT_SEND_TIMEOUT);
    }

    /**
     * Pairs the platform's identity with Spring Boot's auto-configured {@code spring.mail.*}
     * sender. Missing templates are deliberately not checked here: they failed at the first send
     * before, and {@code SmtpMailSender} still fails there.
     *
     * @throws IllegalStateException if {@code notification.mail.from-address} is blank (see
     *         {@link #requireFromAddress})
     */
    @Bean
    @ConditionalOnProperty(name = "notification.mail.provider", havingValue = "smtp")
    public EmailSender systemDefaultSmtpSender(MailProperties mailProperties,
            JavaMailSender javaMailSender) {
        requireFromAddress(mailProperties);
        MailProperties.Smtp smtp = mailProperties.smtp();
        SmtpSettings settings = new SmtpSettings(
                mailProperties.fromAddress(),
                mailProperties.logoImageUrl(),
                smtp == null ? null : smtp.templates());
        return new SmtpMailSender(settings, javaMailSender);
    }

    /**
     * @throws IllegalStateException if {@code smscountry.sender-id} is not set — the one fail-fast
     *         the former {@code @Value("${smscountry.sender-id}")} gave, with no default, kept on
     *         the path where it applies. The auth key and token are deliberately not checked:
     *         they defaulted to empty before and a deployment that has not set them yet must still
     *         start.
     */
    @Bean
    @ConditionalOnProperty(name = "notification.sms.provider", havingValue = "smscountry", matchIfMissing = true)
    public SmsSender systemDefaultSmsSender(WebClient.Builder webClientBuilder,
            SmsCountryProperties properties,
            @Value("${notifications.sms.dry-run:false}") boolean dryRun,
            @Value("${notifications.sms.delivery-report.url:}") String deliveryReportUrl) {
        if (properties.senderId() == null || properties.senderId().isBlank()) {
            throw new IllegalStateException(
                    "smscountry.sender-id must not be blank; set SMSCOUNTRY_SENDER_ID");
        }
        SmsCountrySettings settings = new SmsCountrySettings(
                properties.baseUrl(),
                properties.authKey(),
                properties.authToken(),
                properties.senderId(),
                properties.dltPrincipalEntityId(),
                properties.dltTemplateId(),
                properties.dltHeaderId(),
                // The platform account keeps the one hard-coded text it has always sent. It is not
                // a property: the message must match a DLT registration, so changing it is a
                // registration change, not a restart.
                SmsProviderSettings.SmsCountry.DEFAULT_OTP_TEMPLATE);
        return new SmsCountrySender(webClientBuilder, settings, dryRun, deliveryReportUrl);
    }

    /** As the bean method, asking for no pushed delivery reports. */
    public SmsSender systemDefaultSmsSender(WebClient.Builder webClientBuilder,
            SmsCountryProperties properties, boolean dryRun) {
        return systemDefaultSmsSender(webClientBuilder, properties, dryRun, null);
    }

    /**
     * The platform's own sender address, which every email adapter needs and no binding enforces —
     * {@code MailProperties.fromAddress} carries no {@code @NotBlank}, so a cleared
     * {@code MAIL_FROM_EMAIL} binds null or blank.
     *
     * <p>Unlike {@code fromName}, this cannot be defaulted away: mail with no sender is not mail.
     * SendGrid would put the null in the payload's {@code from} block, which is assembled with
     * {@code Map.of}, and fail per send; SMTP would hand it to
     * {@code SimpleMailMessage.setFrom} and be refused by the relay. Both tenant factories already
     * {@code require} it, so the system default was the only path left that could build a sender
     * with no sender — and it is the path every send takes while the feature flag is off.
     *
     * @throws IllegalStateException if {@code notification.mail.from-address} is null or blank
     */
    private static void requireFromAddress(MailProperties mailProperties) {
        if (mailProperties.fromAddress() == null || mailProperties.fromAddress().isBlank()) {
            throw new IllegalStateException(
                    "notification.mail.from-address must not be blank; set MAIL_FROM_EMAIL");
        }
    }
}
