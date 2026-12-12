CREATE TABLE links (
    id          BIGSERIAL PRIMARY KEY,
    code        VARCHAR(16)   NOT NULL UNIQUE,
    target_url  VARCHAR(2048) NOT NULL,
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE TABLE click_stats (
    code         VARCHAR(16)  NOT NULL,
    bucket_hour  TIMESTAMPTZ  NOT NULL,
    referrer     VARCHAR(512) NOT NULL,
    clicks       BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (code, bucket_hour, referrer)
);
