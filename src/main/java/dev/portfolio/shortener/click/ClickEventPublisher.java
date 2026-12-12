package dev.portfolio.shortener.click;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** Fire-and-forget: a Kafka hiccup must never slow down or fail a redirect. */
@Component
public class ClickEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(ClickEventPublisher.class);

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;
    private final String topic;

    public ClickEventPublisher(KafkaTemplate<String, String> kafka,
                               ObjectMapper mapper,
                               @Value("${app.kafka.clicks-topic}") String topic) {
        this.kafka = kafka;
        this.mapper = mapper;
        this.topic = topic;
    }

    public void publish(String code, String referrer, String userAgent) {
        try {
            String json = mapper.writeValueAsString(new ClickEvent(code, Instant.now(), referrer, userAgent));
            kafka.send(topic, code, json).whenComplete((result, ex) -> {
                if (ex != null) {
                    log.warn("Failed to publish click for {}: {}", code, ex.getMessage());
                }
            });
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("Could not publish click for {}: {}", code, e.getMessage());
        }
    }
}
