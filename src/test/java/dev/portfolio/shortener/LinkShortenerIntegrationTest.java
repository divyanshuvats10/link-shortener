package dev.portfolio.shortener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.shortener.link.CodeGenerator;
import dev.portfolio.shortener.link.Link;
import dev.portfolio.shortener.link.LinkRepository;
import dev.portfolio.shortener.link.LinkService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end tests: the real app against real Postgres, Redis and Kafka, each started in a
 * throwaway Docker container by Testcontainers. @ServiceConnection points Spring at them.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.rate-limit.capacity=5", "app.rate-limit.refill-per-second=1"})
@Testcontainers
class LinkShortenerIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7").withExposedPorts(6379);

    @Container
    @ServiceConnection
    // Kafka 3.9 (KIP-853) also advertises the KRaft controller listener. Testcontainers 1.21 binds it to
    // 0.0.0.0 without advertising it, so Kafka derives "0.0.0.0" and refuses to start. Binding the
    // controller to localhost (it is only used inside this single-node container) fixes that.
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.9.0")
            .withEnv("KAFKA_LISTENERS",
                    "PLAINTEXT://0.0.0.0:9092,BROKER://0.0.0.0:9093,CONTROLLER://localhost:9094");

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper json;

    @Autowired
    StringRedisTemplate redisTemplate;

    @Autowired
    LinkRepository repository;

    // Doesn't follow redirects, so tests see the 302 itself.
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private HttpResponse<String> post(String path, String body, String apiKey) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("X-API-Key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String apiKey, String referer) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("X-API-Key", apiKey);
        if (referer != null) {
            request.header("Referer", referer);
        }
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String createLink(String url, String apiKey) throws Exception {
        HttpResponse<String> res = post("/api/links", "{\"url\":\"" + url + "\"}", apiKey);
        assertThat(res.statusCode()).isEqualTo(201);
        return json.readTree(res.body()).get("code").asText();
    }

    @Test
    void createRedirectAndCountClicksThroughKafka() throws Exception {
        HttpResponse<String> created = post("/api/links", "{\"url\":\"https://example.com/hello\"}", "it-flow");
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode body = json.readTree(created.body());
        String code = body.get("code").asText();
        assertThat(code).matches("[0-9A-Za-z]{7}");
        assertThat(created.headers().firstValue("Location")).hasValue(body.get("shortUrl").asText());

        HttpResponse<String> redirect = get("/" + code, "it-flow", "https://news.example/");
        assertThat(redirect.statusCode()).isEqualTo(302);
        assertThat(redirect.headers().firstValue("Location")).hasValue("https://example.com/hello");
        get("/" + code, "it-flow", null);

        // Cached in Redis on create
        assertThat(redisTemplate.opsForValue().get("link:" + code)).isEqualTo("https://example.com/hello");

        // Click events travel through Kafka to the consumer, which aggregates them in Postgres
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            JsonNode stats = json.readTree(get("/api/links/" + code + "/stats", "it-flow", null).body());
            assertThat(stats.get("totalClicks").asLong()).isEqualTo(2);
            List<String> referrers = new ArrayList<>();
            stats.get("topReferrers").forEach(r -> referrers.add(r.get("referrer").asText()));
            assertThat(referrers).containsExactlyInAnyOrder("https://news.example/", "direct");
        });
    }

    @Test
    void servesTheFrontendWithoutShadowingRedirects() throws Exception {
        HttpResponse<String> index = get("/", "it-ui", null);
        assertThat(index.statusCode()).isEqualTo(200);
        assertThat(index.headers().firstValue("Content-Type")).hasValueSatisfying(ct -> assertThat(ct).startsWith("text/html"));
        assertThat(index.body()).contains("<script src=\"app.js\"");

        assertThat(get("/app.js", "it-ui", null).statusCode()).isEqualTo(200);
        assertThat(get("/app.css", "it-ui", null).statusCode()).isEqualTo(200);

        // Static files and 7-character redirect codes share the root path; codes must still redirect
        String code = createLink("https://example.com/ui", "it-ui");
        assertThat(get("/" + code, "it-ui", null).statusCode()).isEqualTo(302);
    }

    @Test
    void unknownCodeReturns404AndIsNegativelyCached() throws Exception {
        assertThat(get("/Zz9Zz9Z", "it-404", null).statusCode()).isEqualTo(404);
        assertThat(redisTemplate.opsForValue().get("link:Zz9Zz9Z")).startsWith("\u0000");
        assertThat(redisTemplate.getExpire("link:Zz9Zz9Z")).isBetween(1L, 60L);
    }

    @Test
    void invalidInputGetsConsistentJsonErrors() throws Exception {
        HttpResponse<String> badUrl = post("/api/links", "{\"url\":\"ftp://example.com\"}", "it-errors");
        assertThat(badUrl.statusCode()).isEqualTo(400);
        JsonNode error = json.readTree(badUrl.body());
        assertThat(error.get("error").asText()).isEqualTo("validation_failed");
        assertThat(error.get("details").get(0).get("field").asText()).isEqualTo("url");

        HttpResponse<String> malformed = post("/api/links", "{not json", "it-errors");
        assertThat(malformed.statusCode()).isEqualTo(400);
        assertThat(json.readTree(malformed.body()).get("error").asText()).isEqualTo("malformed_request");

        HttpResponse<String> noSuchEndpoint = get("/api/nope", "it-errors", null);
        assertThat(noSuchEndpoint.statusCode()).isEqualTo(404);
        assertThat(json.readTree(noSuchEndpoint.body()).get("error").asText()).isEqualTo("not_found");
    }

    @Test
    void rateLimiterReturns429AfterBurst() throws Exception {
        String code = createLink("https://example.com/limited", "it-setup");
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            statuses.add(get("/api/links/" + code + "/stats", "it-burst", null).statusCode());
        }
        // capacity=5 in this test: the first 5 pass, then requests are rejected until tokens refill
        assertThat(statuses.subList(0, 5)).containsOnly(200);
        assertThat(statuses).contains(429);

        // a different API key has its own bucket
        assertThat(get("/api/links/" + code + "/stats", "it-other", null).statusCode()).isEqualTo(200);
    }

    @Test
    void codeCollisionIsRetriedWithANewCode() {
        repository.saveAndFlush(new Link("DUPLIC8", "https://first.example"));

        Iterator<String> codes = List.of("DUPLIC8", "FRESH01").iterator();
        CodeGenerator collidingGenerator = new CodeGenerator() {
            @Override
            public String next() {
                return codes.next();
            }
        };
        LinkService service = new LinkService(repository, collidingGenerator, redisTemplate, true);

        Link link = service.create("https://second.example");

        assertThat(link.getCode()).isEqualTo("FRESH01");
        assertThat(repository.findByCode("DUPLIC8")).get()
                .extracting(Link::getTargetUrl).isEqualTo("https://first.example");
    }
}
