package dev.portfolio.shortener.click;

import dev.portfolio.shortener.error.ApiError;
import dev.portfolio.shortener.link.LinkRepository;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.List;
import java.util.Map;

@RestController
public class StatsController {

    private final JdbcTemplate jdbc;
    private final LinkRepository links;

    public StatsController(JdbcTemplate jdbc, LinkRepository links) {
        this.jdbc = jdbc;
        this.links = links;
    }

    @GetMapping("/api/links/{code}/stats")
    public ResponseEntity<?> stats(@PathVariable String code, Principal principal) {
        if (!links.existsByCodeAndOwnerId(code, Long.valueOf(principal.getName()))) {
            // Same answer for "doesn't exist" and "not yours", so other people's codes can't be probed.
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiError.of("not_found", "You have no link with this code"));
        }
        Long total = jdbc.queryForObject(
                "SELECT COALESCE(SUM(clicks), 0) FROM click_stats WHERE code = ?", Long.class, code);
        List<Map<String, Object>> byHour = jdbc.queryForList(
                "SELECT bucket_hour, SUM(clicks) AS clicks FROM click_stats WHERE code = ? "
                        + "GROUP BY bucket_hour ORDER BY bucket_hour DESC LIMIT 48", code);
        List<Map<String, Object>> topReferrers = jdbc.queryForList(
                "SELECT referrer, SUM(clicks) AS clicks FROM click_stats WHERE code = ? "
                        + "GROUP BY referrer ORDER BY clicks DESC LIMIT 10", code);
        return ResponseEntity.ok(
                Map.of("code", code, "totalClicks", total, "byHour", byHour, "topReferrers", topReferrers));
    }
}
