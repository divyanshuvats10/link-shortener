"""Fill a local link shortener with demo links and click analytics.

1. Signs in to a demo account (registering it on the first run) and creates links through the real API (POST /api/links).
2. Sends real redirect requests (GET /<code>) with varied referrers and user agents,
   so the current hour's clicks flow app -> Kafka -> consumer -> Postgres.
3. Backfills earlier hours by publishing click events with past timestamps straight
   to the Kafka "clicks" topic. The app's own consumer aggregates them, so history
   goes through the same pipeline as live clicks. These past clicks are simulated.

Uses only the standard library. Needs the app running and `docker compose up -d`.

    python scripts/seed_demo.py --base-url http://localhost:8090
"""

import argparse
import json
import math
import os
import random
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

TARGETS = [
    "https://github.com/spring-projects/spring-boot",
    "https://kafka.apache.org/documentation/",
    "https://redis.io/docs/latest/develop/use/patterns/",
    "https://www.postgresql.org/docs/17/index.html",
    "https://docs.docker.com/compose/",
    "https://kubernetes.io/docs/concepts/workloads/controllers/deployment/",
    "https://grafana.com/docs/k6/latest/",
    "https://martinfowler.com/articles/microservices.html",
    "https://en.wikipedia.org/wiki/Token_bucket",
    "https://aws.amazon.com/elasticache/",
    "https://www.baeldung.com/spring-boot-testcontainers-integration-test",
    "https://roadmap.sh/backend",
]

# (referrer, weight); None means no Referer header -> counted as "direct"
REFERRERS = [
    (None, 30),
    ("https://www.linkedin.com/feed/", 22),
    ("https://www.linkedin.com/in/someone/", 6),
    ("https://twitter.com/", 10),
    ("https://t.co/abc123", 6),
    ("https://news.ycombinator.com/", 8),
    ("https://www.reddit.com/r/java/", 7),
    ("https://github.com/", 6),
    ("https://mail.google.com/", 5),
    ("https://www.google.com/", 9),
]

USER_AGENTS = [
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0 Safari/537.36",
    "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148",
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_6) AppleWebKit/605.1.15 Version/18.1 Safari/605.1.15",
    "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36",
]


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None  # we want the 302 itself, not the target site


opener = urllib.request.build_opener(NoRedirect)


def sign_in(base, email, password):
    """Returns a token for the demo account, creating the account if it doesn't exist yet."""
    for action in ("register", "login"):
        req = urllib.request.Request(
            f"{base}/api/auth/{action}",
            data=json.dumps({"email": email, "password": password}).encode(),
            headers={"Content-Type": "application/json"},
        )
        try:
            with urllib.request.urlopen(req, timeout=10) as res:
                return json.load(res)["token"]
        except urllib.error.HTTPError as e:
            if action == "register" and e.code == 409:
                continue  # already registered: log in instead
            sys.exit(f"Could not {action} {email}: HTTP {e.code} {e.read().decode()}")


def create_link(base, url, token):
    req = urllib.request.Request(
        f"{base}/api/links",
        data=json.dumps({"url": url}).encode(),
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {token}"},
        method="POST",
    )
    for attempt in range(5):
        try:
            with urllib.request.urlopen(req, timeout=10) as res:
                return json.load(res)
        except urllib.error.HTTPError as e:
            if e.code == 429:  # rate limited: back off and retry
                time.sleep(1 + attempt)
                continue
            raise
    raise RuntimeError("rate limited too many times")


def click(base, code, referrer, user_agent):
    headers = {"User-Agent": user_agent}
    if referrer:
        headers["Referer"] = referrer
    try:
        opener.open(urllib.request.Request(f"{base}/{code}", headers=headers), timeout=10)
    except urllib.error.HTTPError as e:
        if e.code != 302:
            raise


def pick_referrer(rng):
    refs, weights = zip(*REFERRERS)
    return rng.choices(refs, weights=weights)[0]


def hourly_weight(dt):
    """Busier in the (IST) afternoon/evening, quiet at night."""
    local_hour = (dt + timedelta(hours=5, minutes=30)).hour
    return 0.15 + math.exp(-((local_hour - 19) ** 2) / 18) + 0.5 * math.exp(-((local_hour - 11) ** 2) / 8)


def backfill_events(links, hours, total, rng):
    """Click events spread over the past `hours` hours (excluding the current one)."""
    now = datetime.now(timezone.utc).replace(minute=0, second=0, microsecond=0)
    slots = [now - timedelta(hours=h) for h in range(1, hours + 1)]
    slot_weights = [hourly_weight(s) for s in slots]
    popularity = [1 / (i + 1) ** 0.9 for i in range(len(links))]  # a few links get most clicks
    events = []
    for _ in range(total):
        link = rng.choices(links, weights=popularity)[0]
        start = rng.choices(slots, weights=slot_weights)[0]
        at = start + timedelta(seconds=rng.randrange(3600))
        events.append({
            "code": link["code"],
            "at": at.isoformat().replace("+00:00", "Z"),
            "referrer": pick_referrer(rng),
            "userAgent": rng.choice(USER_AGENTS),
        })
    return events


def publish_to_kafka(events, project_dir):
    lines = "\n".join(json.dumps(e) for e in events) + "\n"
    cmd = ["docker", "compose", "exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-producer.sh",
           "--bootstrap-server", "localhost:9092", "--topic", "clicks"]
    subprocess.run(cmd, input=lines.encode(), cwd=project_dir, check=True,
                   env={**os.environ, "MSYS_NO_PATHCONV": "1"})  # stop Git Bash rewriting /opt/... paths


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--base-url", default="http://localhost:8080")
    p.add_argument("--email", default="demo@example.com", help="account that will own the links")
    p.add_argument("--password", default="local-demo-only", help="its password (change it anywhere but localhost)")
    p.add_argument("--links", type=int, default=10, help="links to create (max %d)" % len(TARGETS))
    p.add_argument("--live-clicks", type=int, default=250, help="real redirect requests to send now")
    p.add_argument("--history-hours", type=int, default=48, help="hours of simulated past clicks (0 = none)")
    p.add_argument("--history-clicks", type=int, default=2500)
    p.add_argument("--seed", type=int, default=None, help="random seed, for repeatable data")
    args = p.parse_args()

    rng = random.Random(args.seed)
    base = args.base_url.rstrip("/")
    project_dir = Path(__file__).resolve().parent.parent

    token = sign_in(base, args.email, args.password)
    print(f"Creating {args.links} links on {base} as {args.email} ...")
    links = [create_link(base, url, token) for url in rng.sample(TARGETS, min(args.links, len(TARGETS)))]

    print(f"Sending {args.live_clicks} real redirect requests ...")
    popularity = [1 / (i + 1) ** 0.9 for i in range(len(links))]
    for i in range(args.live_clicks):
        link = rng.choices(links, weights=popularity)[0]
        click(base, link["code"], pick_referrer(rng), rng.choice(USER_AGENTS))
        if i % 50 == 49:
            print(f"  {i + 1}/{args.live_clicks}")

    if args.history_hours > 0 and args.history_clicks > 0:
        print(f"Publishing {args.history_clicks} simulated past clicks over {args.history_hours} h to Kafka ...")
        publish_to_kafka(backfill_events(links, args.history_hours, args.history_clicks, rng), project_dir)

    print("\nWaiting for the consumer to catch up ...")
    time.sleep(4)
    print(f"\n{'Clicks':>7}  Analytics page")
    for link in links:
        req = urllib.request.Request(f"{base}/api/links/{link['code']}/stats", headers={"Authorization": f"Bearer {token}"})
        with urllib.request.urlopen(req, timeout=10) as res:
            total = json.load(res)["totalClicks"]
        print(f"{total:>7}  {base}/#stats/{link['code']}   -> {link['targetUrl']}")


if __name__ == "__main__":
    try:
        main()
    except urllib.error.URLError as e:
        sys.exit(f"Could not reach the app: {e}. Is it running, and is --base-url right?")
