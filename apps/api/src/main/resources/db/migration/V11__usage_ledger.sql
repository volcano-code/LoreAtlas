-- Monetary rates are per million tokens. The locked rate survives tariff changes.
CREATE TABLE usage_ledger (
    attempt_id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    job_id VARCHAR(36) NOT NULL,
    day_utc DATE NOT NULL,
    state VARCHAR(12) NOT NULL CHECK (state IN ('held','settled','released')),
    provider VARCHAR(64) NOT NULL,
    model VARCHAR(200) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    tariff_version VARCHAR(80) NOT NULL,
    input_rate DECIMAL(20,8) NOT NULL,
    output_rate DECIMAL(20,8) NOT NULL,
    cache_rate DECIMAL(20,8) NOT NULL,
    max_cost DECIMAL(24,8) NOT NULL,
    cost DECIMAL(24,8) NOT NULL DEFAULT 0,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    cached_tokens BIGINT NOT NULL DEFAULT 0
);
CREATE INDEX usage_by_owner ON usage_ledger(account_id,currency,day_utc);
CREATE INDEX usage_by_job ON usage_ledger(job_id);
ALTER TABLE document_uploads ADD COLUMN allow_translate BOOLEAN NOT NULL DEFAULT FALSE;
