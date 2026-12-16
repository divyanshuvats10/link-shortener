# Link Shortener

A link shortener built to measure how it performs under load. It uses Spring Boot 3 on Java 21, PostgreSQL, Redis (for caching and rate limiting) and Kafka (for click analytics).

![Java 21](https://img.shields.io/badge/Java_21-ED8B00?logo=openjdk&logoColor=white) ![Spring Boot](https://img.shields.io/badge/Spring_Boot_3-6DB33F?logo=springboot&logoColor=white) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL_17-4169E1?logo=postgresql&logoColor=white) ![Redis](https://img.shields.io/badge/Redis_7-DC382D?logo=redis&logoColor=white) ![Kafka](https://img.shields.io/badge/Kafka_3.9-231F20?logo=apachekafka&logoColor=white) ![k6](https://img.shields.io/badge/k6-7D64FF?logo=k6&logoColor=white)

![Analytics page for a short link](docs/screenshots/analytics.png)

### Highlights

- **Redis cache in front of Postgres**: at 2,000 redirects/s, p95 latency drops from 180 ms to about 11 ms (about 17×), measured with k6. See [Load testing](#load-testing).
- **Click analytics through Kafka**: each redirect publishes a click event, and a consumer rolls them up into hourly stats per link and source.
- **Per-API-key rate limiting**: a Redis token bucket in a Lua script, so the check is atomic.
- **Keeps redirecting when Redis or Kafka fail**: it falls back to Postgres, drops analytics events rather than blocking a redirect, and caches 404s. See [Reliability](#reliability).
- **Tested against real infrastructure**: JUnit 5 and Mockito unit tests, plus Testcontainers integration tests with Postgres, Redis and Kafka.
- **Built-in web UI** served by Spring Boot: shorten links and view analytics charts, in light and dark mode, on desktop and mobile.

## Screenshots

| Shorten | Analytics (dark mode) | Mobile |
|---|---|---|
| ![Shorten page with recent links](docs/screenshots/shorten.png) | ![Analytics page in dark mode](docs/screenshots/analytics-dark.png) | ![Analytics page on a phone](docs/screenshots/analytics-mobile.png) |

Screenshots use the demo data from `scripts/seed_demo.py` (see [Web UI](#web-ui)).

## Architecture

```
            POST /api/links                 GET /{code}
                  │                              │
        ┌─────────▼──────────┐        ┌──────────▼──────────┐
        │ RateLimitFilter    │        │ LinkService.resolve │
        │ (Redis token bucket│        │  Redis ──miss──► PG │
        │  Lua, per API key) │        └──────────┬──────────┘
        └─────────┬──────────┘                   │ 302 + async
                  ▼                              ▼
             PostgreSQL                   Kafka "clicks"
                                                 │
                                   ClickEventConsumer (hourly upsert)
                                                 ▼
                                      click_stats ◄── GET /api/links/{code}/stats
```

## Web UI

Open `http://localhost:8080/` once the app is running. The UI is plain HTML, CSS and JS in `src/main/resources/static/`, served by Spring Boot itself, so there is no separate build step or extra deployment.

- **Shorten**: paste a URL (`https://` is added if missing), copy the short link, and keep a list of recent links stored only in your browser.
- **Analytics** (`/#stats/<code>`): total clicks, clicks in the last 24 hours, busiest hour, and top source, plus an hourly column chart and a top-sources bar chart. Charts are hand-drawn SVG with hover/focus tooltips and a table view. They adapt to light/dark mode and mobile widths.
- All user-supplied text is inserted with `textContent`, never `innerHTML`, so a malicious target URL can't inject markup.

Demo data: `python scripts/seed_demo.py --base-url http://localhost:8080` creates 10 links, sends 250 real redirect requests, and publishes 2,500 simulated clicks from the past 48 hours to Kafka, so the charts have history. It uses only the Python standard library.

Front-end development without rebuilding the jar:

```powershell
java -jar target/link-shortener-0.1.0.jar --spring.web.resources.static-locations=file:src/main/resources/static/
```

## Run locally

```powershell
docker compose up -d              # Postgres, Redis, Kafka
./mvnw spring-boot:run            # or: docker compose --profile app up --build
```

```powershell
curl.exe -X POST localhost:8080/api/links -H "Content-Type: application/json" -d '{\"url\":\"https://example.com\"}'
curl.exe -i localhost:8080/<code>
curl.exe localhost:8080/api/links/<code>/stats
```

## Load testing

```powershell
k6 run -e TARGET_RPS=2000 k6/redirect-load.js
```

### Results (2026-12-12, local baseline)

Setup: a single Windows laptop (15 GB RAM). The app runs on the host JVM (Java 21). Postgres, Redis and Kafka run in Docker Desktop. k6 runs in Docker and calls `host.docker.internal`, using a pool of 200 links, after a 30s warm-up at 500 RPS.

| Scenario | Target RPS | Duration | Requests | p50 | p95 | p99 | Failed |
|---|---|---|---|---|---|---|---|
| Redirect, Redis cache | 1,000 | 1m | 60,001 | 2.99 ms | 4.28 ms | 12.79 ms | 0% |
| Redirect, Redis cache | 2,000 | 1m | 119,733 | 3.30 ms | 5.58 ms | 14.98 ms | 0.25% |

Notes:
- At 2,000 RPS, k6 dropped 270 iterations (0.2%) because the load generator shares the laptop with the app. The 307 failures had no matching errors in the server log. A 30-second repeat at 2,000 RPS had no failures.
- Still to measure: a run on AWS with the load generator on a separate machine.

### Cache vs no cache (same session, back to back)

Each configuration got a fresh JVM, a 30s warm-up at 500 RPS, then 1 minute at each rate. Toggle with `CACHE_ENABLED=false`.

| Rate | Cache | p50 | p95 | p99 | Max | Failed | Dropped by k6 |
|---|---|---|---|---|---|---|---|
| 1,000/s | off (Postgres only) | 3.83 ms | 8.13 ms | 21.77 ms | 54 ms | 0% | 0 |
| 1,000/s | **Redis** | 3.54 ms | 7.50 ms | 20.33 ms | 71 ms | 0.01% | 0 |
| 2,000/s | off (Postgres only) | 6.43 ms | **180.31 ms** | **337.53 ms** | 1.07 s | 0.09% | 2,193 |
| 2,000/s | **Redis** | 3.81 ms | **10.70 ms** | **23.06 ms** | 59 ms | 0.03% | 0 |

At 2,000 RPS, Postgres alone becomes the bottleneck. Requests queue for the 20-connection Hikari pool, p95 rises to 180 ms, and k6 can't keep up with its schedule. With Redis in front, p95 stays around 11 ms: **about 17× lower p95 and 15× lower p99**. At 1,000 RPS, Postgres keeps up, so the cache makes little difference.

Run-to-run variation on one laptop is noticeable: the earlier cached run at 2,000/s gave p95 5.58 ms, this one 10.70 ms. Report a range, or the median of several runs.

| Scenario | RPS | p95 | p99 | Error rate |
|---|---|---|---|---|
| Redirect, AWS deployment | | | | |

## Reliability

Redis and Kafka make the service faster; they are not allowed to take it down.

| Failure | What happens |
|---|---|
| Redis unreachable | Redirects and link creation fall back to Postgres only (logged as a warning). The rate limiter **fails open**: requests are allowed rather than rejected while limits can't be checked. |
| Unknown short code | 404, and the miss is cached for 60 s (negative caching), so scanners hammering random codes don't reach Postgres every time. |
| Two requests draw the same random code | The `UNIQUE` constraint on `links.code` rejects the second insert; it retries with a new code (up to 5 attempts). No check-then-insert race. |
| Bad input | Consistent JSON errors: `{"error":"validation_failed","message":...,"details":[{"field":"url",...}]}`; unexpected errors return a generic 500 without leaking stack traces or SQL. |
| Kafka slow or down | Click events are sent fire-and-forget. `max.block.ms` is capped at 500 ms (the default is 60 s), so an outage adds at most that to a redirect instead of hanging it. Clicks during the outage are logged and dropped: analytics are best-effort, redirects are not. |

## Tests

```powershell
./mvnw verify      # needs Docker running
```

- **Unit tests** (Mockito): cache hit/miss, negative caching, Redis outage fallback, rate limiter 429 and fail-open.
- **Integration tests** (Testcontainers): the real app against throwaway Postgres 17, Redis 7 and Kafka 3.9 containers. They cover create → 302 redirect → click counted through Kafka → stats, 404 plus negative cache, JSON error responses, rate limiting per API key, and code-collision retry against the real unique constraint.

## Roadmap (8-week plan)
- [x] Week 1–4 scaffold: create/redirect, Redis cache, Kafka analytics, rate limiter
- [x] Testcontainers integration tests (Postgres, Redis, Kafka)
- [x] Global error handler, Redis fallback, negative caching, collision retry
- [x] Web UI: shorten, history, analytics charts
- [ ] Country analytics (GeoIP lookup in consumer)
- [ ] Kubernetes manifests + AWS deploy (ECS/EKS, RDS, ElastiCache, MSK or Redpanda)
- [ ] k6 results + tuning notes (indexes, Hikari pool, Kafka batching)
