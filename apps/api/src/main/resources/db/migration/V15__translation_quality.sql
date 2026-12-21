CREATE TABLE translation_reviews (
    job_id VARCHAR(36) NOT NULL,
    ordinal INTEGER NOT NULL,
    version BIGINT NOT NULL,
    code VARCHAR(48) NOT NULL,
    encrypted_reason BYTEA NOT NULL,
    PRIMARY KEY(job_id,ordinal,version,code),
    FOREIGN KEY(job_id,ordinal,version) REFERENCES translation_revisions(job_id,ordinal,version) ON DELETE CASCADE
);

-- Store privately imported terms separately from public metadata releases.
CREATE TABLE glossary_imports (
    version_id VARCHAR(120) PRIMARY KEY REFERENCES glossary_versions(version_id) ON DELETE CASCADE,
    encrypted_terms BYTEA NOT NULL
);
