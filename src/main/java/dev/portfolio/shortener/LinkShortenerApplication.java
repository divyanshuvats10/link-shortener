package dev.portfolio.shortener;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import java.util.TimeZone;

@SpringBootApplication
@ConfigurationPropertiesScan
public class LinkShortenerApplication {
    public static void main(String[] args) {
        // Run in UTC regardless of the host's zone: timestamps are stored as UTC, and the
        // Postgres driver sends the JVM zone on connect (legacy names like Asia/Calcutta are rejected).
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(LinkShortenerApplication.class, args);
    }
}
