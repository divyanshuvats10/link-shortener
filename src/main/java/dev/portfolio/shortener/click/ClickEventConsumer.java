package dev.portfolio.shortener.click;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;

/** Aggregates click events into hourly buckets per code and referrer. */
@Component
public class ClickEventConsumer {

    private static final String UPSERT = """
            INSERT INTO click_stats (code, bucket_hour, referrer, clicks)
            VALUES (?, ?, ?, 1)
            ON CONFLICT (code, bucket_hour, referrer)
            DO UPDATE SET clicks = click_stats.clicks + 1
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public ClickEventConsumer(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @KafkaListener(topics = "${app.kafka.clicks-topic}", groupId = "click-aggregator")
    public void onClick(String payload) throws Exception {
        ClickEvent event = mapper.readValue(payload, ClickEvent.class);
        String referrer = event.referrer() == null || event.referrer().isBlank() ? "direct" : event.referrer();
        Timestamp bucket = Timestamp.from(event.at().truncatedTo(ChronoUnit.HOURS));
        jdbc.update(UPSERT, event.code(), bucket, referrer);
    }
}
