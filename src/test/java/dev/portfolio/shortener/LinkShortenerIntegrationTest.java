package dev.portfolio.shortener;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.portfolio.shortener.account.Account;
import dev.portfolio.shortener.account.AccountRepository;
import dev.portfolio.shortener.link.CodeGenerator;
import dev.portfolio.shortener.link.Link;
import dev.portfolio.shortener.link.LinkRepository;
import dev.portfolio.shortener.link.LinkService;
import dev.portfolio.shortener.security.ApiKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

    @Autowired
    AccountRepository accounts;

    @Autowired
    JwtEncoder jwtEncoder;

    // One account per name, with a real API key; static because the database outlives each test instance.
    private static final Map<String, String> API_KEYS = new ConcurrentHashMap<>();

    private String keyOf(String name) {
        return API_KEYS.computeIfAbsent(name, n -> {
            String key = ApiKeys.generate();
            Account account = new Account(n + "@test.example", "unused");
            account.setApiKeyHash(ApiKeys.hash(key));
            accounts.saveAndFlush(account);
            return key;
        });
    }

    @BeforeEach
    void resetRateLimits() {
        redisTemplate.delete(redisTemplate.keys("ratelimit:*"));
    }

    // Doesn't follow redirects, so tests see the 302 itself.
    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    private HttpResponse<String> post(String path, String body, String account) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("X-API-Key", keyOf(account))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String account, String referer) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("X-API-Key", keyOf(account));
        if (referer != null) {
            request.header("Referer", referer);
        }
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String createLink(String url, String account) throws Exception {
        HttpResponse<String> res = post("/api/links", "{\"url\":\"" + url + "\"}", account);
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
        String code = createLink("https://example.com/limited", "it-burst");
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            statuses.add(get("/api/links/" + code + "/stats", "it-burst", null).statusCode());
        }
        // capacity=5 in this test, and creating the link used one: the next 4 pass, then requests are rejected until tokens refill
        assertThat(statuses.subList(0, 4)).containsOnly(200);
        assertThat(statuses).contains(429);

        // a different account has its own bucket
        assertThat(post("/api/links", "{\"url\":\"https://example.com/other\"}", "it-other").statusCode()).isEqualTo(201);

        // an invented API key is rejected rather than given a fresh bucket
        assertThat(send("GET", "/api/links/" + code + "/stats", null, "X-API-Key", "invented").statusCode()).isEqualTo(401);
    }

    @Test
    void codeCollisionIsRetriedWithANewCode() {
        repository.saveAndFlush(new Link("DUPLIC8", "https://first.example", null));

        Iterator<String> codes = List.of("DUPLIC8", "FRESH01").iterator();
        CodeGenerator collidingGenerator = new CodeGenerator() {
            @Override
            public String next() {
                return codes.next();
            }
        };
        LinkService service = new LinkService(repository, collidingGenerator, redisTemplate, true);

        Link link = service.create("https://second.example", null);

        assertThat(link.getCode()).isEqualTo("FRESH01");
        assertThat(repository.findByCode("DUPLIC8")).get()
                .extracting(Link::getTargetUrl).isEqualTo("https://first.example");
    }

    /** Sends a request with exactly the given headers (name, value, name, value, ...). */
    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String credentials(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }

    @Test
    void registerLoginAndUseTheToken() throws Exception {
        HttpResponse<String> registered = send("POST", "/api/auth/register", credentials("Flow@test.example", "correct-horse"));
        assertThat(registered.statusCode()).isEqualTo(201);
        Account account = accounts.findByEmail("flow@test.example").orElseThrow(); // stored lower-case
        assertThat(account.getPasswordHash()).startsWith("$2").doesNotContain("correct-horse");

        HttpResponse<String> login = send("POST", "/api/auth/login", credentials("flow@test.example", "correct-horse"));
        assertThat(login.statusCode()).isEqualTo(200);
        String bearer = "Bearer " + json.readTree(login.body()).get("token").asText();

        HttpResponse<String> created = send("POST", "/api/links", "{\"url\":\"https://example.com/jwt\"}", "Authorization", bearer);
        assertThat(created.statusCode()).isEqualTo(201);
        String code = json.readTree(created.body()).get("code").asText();
        assertThat(repository.findByCode(code).orElseThrow().getOwnerId()).isEqualTo(account.getId());

        // An API key acts as the same account, and issuing a new one revokes the old one
        String first = json.readTree(send("POST", "/api/account/api-key", null, "Authorization", bearer).body()).get("apiKey").asText();
        assertThat(send("GET", "/api/links/" + code + "/stats", null, "X-API-Key", first).statusCode()).isEqualTo(200);
        send("POST", "/api/account/api-key", null, "Authorization", bearer);
        assertThat(send("GET", "/api/links/" + code + "/stats", null, "X-API-Key", first).statusCode()).isEqualTo(401);
    }

    @Test
    void badRegistrationsAndLoginsAreRejected() throws Exception {
        assertThat(send("POST", "/api/auth/register", credentials("dup@test.example", "long-enough")).statusCode()).isEqualTo(201);
        assertThat(send("POST", "/api/auth/register", credentials("DUP@test.example", "long-enough")).statusCode()).isEqualTo(409);
        // 40 characters but 80 bytes: over BCrypt's limit
        assertThat(send("POST", "/api/auth/register", credentials("long@test.example", "\u00e9".repeat(40))).statusCode()).isEqualTo(400);

        HttpResponse<String> wrongPassword = send("POST", "/api/auth/login", credentials("dup@test.example", "not-the-one"));
        HttpResponse<String> unknownEmail = send("POST", "/api/auth/login", credentials("nobody@test.example", "not-the-one"));
        assertThat(wrongPassword.statusCode()).isEqualTo(401);
        assertThat(unknownEmail.statusCode()).isEqualTo(401);
        assertThat(unknownEmail.body()).isEqualTo(wrongPassword.body()); // doesn't reveal which emails exist
    }

    @Test
    void apiRejectsMissingAndForgedCredentials() throws Exception {
        String body = "{\"url\":\"https://example.com\"}";
        HttpResponse<String> anonymous = send("POST", "/api/links", body);
        assertThat(anonymous.statusCode()).isEqualTo(401);
        assertThat(json.readTree(anonymous.body()).get("error").asText()).isEqualTo("unauthorized");

        assertThat(send("POST", "/api/links", body, "X-API-Key", "made-up").statusCode()).isEqualTo(401);

        // alg=none, subject 1
        String unsigned = "eyJhbGciOiJub25lIn0.eyJpc3MiOiJsaW5rLXNob3J0ZW5lciIsInN1YiI6IjEifQ.";
        assertThat(send("POST", "/api/links", body, "Authorization", "Bearer " + unsigned).statusCode()).isEqualTo(401);

        String good = token("link-shortener", Instant.now().plusSeconds(600));
        String[] parts = good.split("\\.");
        String tampered = parts[0] + "." + parts[1] + "." + new StringBuilder(parts[2]).reverse();
        assertThat(send("POST", "/api/links", body, "Authorization", "Bearer " + tampered).statusCode()).isEqualTo(401);

        String expired = token("link-shortener", Instant.now().minusSeconds(300));
        assertThat(send("POST", "/api/links", body, "Authorization", "Bearer " + expired).statusCode()).isEqualTo(401);

        String wrongIssuer = token("someone-else", Instant.now().plusSeconds(600));
        assertThat(send("POST", "/api/links", body, "Authorization", "Bearer " + wrongIssuer).statusCode()).isEqualTo(401);
    }

    private String token(String issuer, Instant expiresAt) {
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer(issuer).subject("1")
                .issuedAt(expiresAt.minusSeconds(3600)).expiresAt(expiresAt).build();
        return jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    @Test
    void onlyTheOwnerSeesStats() throws Exception {
        String code = createLink("https://example.com/private", "it-owner");
        assertThat(get("/api/links/" + code + "/stats", "it-owner", null).statusCode()).isEqualTo(200);

        HttpResponse<String> notYours = get("/api/links/" + code + "/stats", "it-stranger", null);
        HttpResponse<String> missing = get("/api/links/Nothing/stats", "it-stranger", null);
        assertThat(notYours.statusCode()).isEqualTo(404);
        assertThat(notYours.body()).isEqualTo(missing.body());
    }

    @Test
    void redirectsArePublicAndOtherPathsAreClosed() throws Exception {
        String code = createLink("https://example.com/public", "it-public");
        assertThat(send("GET", "/" + code, null).statusCode()).isEqualTo(302);
        assertThat(send("HEAD", "/" + code, null).statusCode()).isEqualTo(302); // link previews use HEAD
        assertThat(send("GET", "/" + code, null, "X-API-Key", "made-up").statusCode()).isEqualTo(302);

        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/actuator/metrics", null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/", null).headers().firstValue("Content-Security-Policy")).isPresent();
    }
}
