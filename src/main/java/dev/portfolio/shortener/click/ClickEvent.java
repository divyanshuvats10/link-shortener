package dev.portfolio.shortener.click;

import java.time.Instant;

public record ClickEvent(String code, Instant at, String referrer, String userAgent) {
}
