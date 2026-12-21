CREATE TABLE translation_attempts (
    id VARCHAR(36) PRIMARY KEY REFERENCES usage_ledger(attempt_id) ON DELETE CASCADE,
    job_id VARCHAR(36) NOT NULL REFERENCES translation_jobs(id) ON DELETE CASCADE,
    first_ordinal INTEGER NOT NULL,
    batch_size INTEGER NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    state VARCHAR(24) NOT NULL CHECK (state IN ('sent','settled','not_sent','uncertain','invalid')),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    receipt_id VARCHAR(64)
);
CREATE INDEX translation_attempt_job ON translation_attempts(job_id,state);
CREATE TABLE translation_cache (
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    revision_id VARCHAR(36) NOT NULL REFERENCES document_revisions(id) ON DELETE CASCADE,
    fingerprint VARCHAR(64) NOT NULL,
    translated BYTEA NOT NULL,
    PRIMARY KEY(account_id,revision_id,fingerprint)
);
