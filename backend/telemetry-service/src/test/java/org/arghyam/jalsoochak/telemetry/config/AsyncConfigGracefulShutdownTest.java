package org.arghyam.jalsoochak.telemetry.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Closes a web context, as SIGTERM does, while a request that queues async work is still in flight. */
class AsyncConfigGracefulShutdownTest {

    @Test
    void aRequestInFlightDuringGracefulShutdownCanStillQueueWork() throws Exception {
        ConfigurableApplicationContext context = new SpringApplicationBuilder(WebApp.class)
                .web(WebApplicationType.SERVLET)
                .run("--spring.config.name=async-graceful-shutdown-test", "--spring.main.banner-mode=off",
                        "--server.port=0", "--server.shutdown=graceful",
                        "--spring.lifecycle.timeout-per-shutdown-phase=10s");
        Probe probe = context.getBean(Probe.class);
        try {
            MeterRegistry meterRegistry = context.getBean(MeterRegistry.class);
            ThreadPoolExecutor whatsAppSync = context.getBean(AsyncConfig.WHATSAPP_SYNC_EXECUTOR,
                    ThreadPoolTaskExecutor.class).getThreadPoolExecutor();
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();

            CompletableFuture<HttpResponse<Void>> response = HttpClient.newHttpClient().sendAsync(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/submit")).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertThat(probe.inFlight.await(5, TimeUnit.SECONDS)).isTrue();

            CompletableFuture<Void> closed = CompletableFuture.runAsync(context::close);
            // A drain that runs before the web drain shuts the pools down at once; give it the time to.
            awaitShutdown(whatsAppSync, 1_000);
            probe.release.countDown();
            closed.get(30, TimeUnit.SECONDS);

            assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(204);
            assertThat(probe.ran.getCount()).isZero();
            assertThat(meterRegistry.find(CountingRejectedExecutionHandler.METRIC).tag("reason", "shutdown")
                    .counters()).allSatisfy(counter -> assertThat(counter.count()).isZero());
        } finally {
            probe.release.countDown();
            context.close();
        }
    }

    private static void awaitShutdown(ThreadPoolExecutor pool, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (!pool.isShutdown() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    static class Probe {
        final CountDownLatch inFlight = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch ran = new CountDownLatch(2);
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(ServletWebServerFactoryAutoConfiguration.class)
    @Import(AsyncConfig.class)
    static class WebApp {

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        Probe probe() {
            return new Probe();
        }

        /** Holds the request until released, then queues work on both executors. */
        @Bean
        ServletRegistrationBean<HttpServlet> submitServlet(
                Probe probe,
                @Qualifier(AsyncConfig.WHATSAPP_SYNC_EXECUTOR) ThreadPoolTaskExecutor whatsAppSync,
                @Qualifier(AsyncConfig.KAFKA_PUBLISHER_EXECUTOR) ThreadPoolTaskExecutor kafkaPublisher) {
            HttpServlet servlet = new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) {
                    probe.inFlight.countDown();
                    try {
                        probe.release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    whatsAppSync.execute(probe.ran::countDown);
                    kafkaPublisher.execute(probe.ran::countDown);
                    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                }
            };
            return new ServletRegistrationBean<>(servlet, "/submit");
        }
    }
}
