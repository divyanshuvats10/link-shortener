package dev.portfolio.shortener.click;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
public class StatsController {

    private final JdbcTemplate jdbc;

    public StatsController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/links/{code}/stats")
    public Map<String, Object> stats(@PathVariable String code) {
        Long total = jdbc.queryForObject(
                "SELECT COALESCE(SUM(clicks), 0) FROM click_stats WHERE code = ?", Long.class, code);
        List<Map<String, Object>> byHour = jdbc.queryForList(
                "SELECT bucket_hour, SUM(clicks) AS clicks FROM click_stats WHERE code = ? "
                        + "GROUP BY bucket_hour ORDER BY bucket_hour DESC LIMIT 48", code);
        List<Map<String, Object>> topReferrers = jdbc.queryForList(
                "SELECT referrer, SUM(clicks) AS clicks FROM click_stats WHERE code = ? "
                        + "GROUP BY referrer ORDER BY clicks DESC LIMIT 10", code);
        return Map.of("code", code, "totalClicks", total, "byHour", byHour, "topReferrers", topReferrers);
    }
}
