package org.arghyam.jalsoochak.telemetry.kafka;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.arghyam.jalsoochak.telemetry.repository.TenantConfigRepository;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class KafkaConsumer {

    private final ObjectMapper objectMapper;
    private final TenantConfigRepository tenantConfigRepository;

    /** Logs the event type, never the payload. */
    @KafkaListener(topics = "tenant-service-topic", groupId = "${spring.kafka.consumer.group-id}")
    public void consumeTenantServiceEvent(String message) {
        try {
            JsonNode event = objectMapper.readTree(message);
            String eventType = event.path("eventType").asText(null);
            log.debug("[telemetry-service] Received tenant-service-topic event [eventType={}]", eventType);
            if (!"TENANT_CONFIG_UPDATED".equals(eventType)) {
                return;
            }
            JsonNode tenantIdNode = event.get("tenantId");
            if (tenantIdNode == null || !tenantIdNode.canConvertToInt()) {
                log.warn("[telemetry-service] TENANT_CONFIG_UPDATED missing valid tenantId, skipping");
                return;
            }
            Integer tenantId = tenantIdNode.asInt();
            tenantConfigRepository.invalidateTenantConfigCache(tenantId);
            log.info("[telemetry-service] Invalidated tenant config cache [tenantId={}]", tenantId);
        } catch (Exception e) {
            log.warn("[telemetry-service] Failed to process tenant-service-topic message: {}", e.getMessage());
        }
    }
}
