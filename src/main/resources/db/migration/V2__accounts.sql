CREATE TABLE accounts (
    id             BIGSERIAL PRIMARY KEY,
    email          VARCHAR(254) NOT NULL UNIQUE,
    password_hash  VARCHAR(100) NOT NULL,
    api_key_hash   VARCHAR(64)  UNIQUE,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- Nullable: links created before accounts existed keep redirecting but have no owner.
ALTER TABLE links ADD COLUMN owner_id BIGINT REFERENCES accounts (id);
