CREATE TABLE translation_quotes (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    revision_id VARCHAR(36) NOT NULL REFERENCES document_revisions(id) ON DELETE CASCADE,
    plan_json TEXT NOT NULL,
    model VARCHAR(200) NOT NULL,
    tariff_version VARCHAR(80) NOT NULL,
    estimated_tokens BIGINT NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX translation_quote_expiry ON translation_quotes(expires_at);
CREATE TABLE translation_jobs (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    revision_id VARCHAR(36) NOT NULL REFERENCES document_revisions(id) ON DELETE CASCADE,
    quote_id VARCHAR(36) NOT NULL UNIQUE,
    request_key VARCHAR(36) NOT NULL,
    parent_job_id VARCHAR(36),
    scope VARCHAR(16) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    glossary_version VARCHAR(120) NOT NULL REFERENCES glossary_versions(version_id) ON DELETE CASCADE,
    model VARCHAR(200) NOT NULL,
    tariff_version VARCHAR(80) NOT NULL,
    estimated_tokens BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL CHECK (status IN ('queued','running','paused','failed','cancelled','succeeded','interrupted','review_required')),
    version BIGINT NOT NULL DEFAULT 1,
    completed INTEGER NOT NULL DEFAULT 0,
    total INTEGER NOT NULL,
    cache_hits INTEGER NOT NULL DEFAULT 0,
    failed_ordinal INTEGER,
    reason VARCHAR(64),
    claim_id VARCHAR(36),
    lease_until TIMESTAMP WITH TIME ZONE,
    next_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    retries INTEGER NOT NULL DEFAULT 0,
    UNIQUE(account_id,request_key),
    CHECK (completed>=0 AND completed<=total AND total>0)
);
CREATE INDEX translation_pending ON translation_jobs(status,next_at);
CREATE INDEX translation_by_document ON translation_jobs(revision_id);
CREATE TABLE translation_segments (
    job_id VARCHAR(36) NOT NULL REFERENCES translation_jobs(id) ON DELETE CASCADE,
    ordinal INTEGER NOT NULL,
    chapter INTEGER NOT NULL,
    block_index INTEGER NOT NULL,
    parent_ordinal INTEGER,
    source_text BYTEA,
    target_text BYTEA,
    term_ids TEXT,
    PRIMARY KEY(job_id,ordinal),
    UNIQUE(job_id,chapter,block_index)
);
CREATE TABLE translation_events (
    job_id VARCHAR(36) NOT NULL REFERENCES translation_jobs(id) ON DELETE CASCADE,
    version BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL,
    completed INTEGER NOT NULL,
    PRIMARY KEY(job_id,version)
);
