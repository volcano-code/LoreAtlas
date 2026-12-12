CREATE TABLE reading_states (
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    revision_id VARCHAR(36) NOT NULL REFERENCES document_revisions(id) ON DELETE CASCADE,
    match_key VARCHAR(64),
    version BIGINT NOT NULL CHECK (version >= 0),
    encrypted_state BYTEA,
    PRIMARY KEY (account_id, revision_id),
    UNIQUE (account_id, match_key),
    CHECK ((version = 0 AND encrypted_state IS NULL) OR (version > 0 AND encrypted_state IS NOT NULL))
);

CREATE TABLE reading_mutations (
    account_id VARCHAR(36) NOT NULL,
    revision_id VARCHAR(36) NOT NULL,
    mutation_id VARCHAR(36) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    applied_version BIGINT NOT NULL,
    PRIMARY KEY (account_id, revision_id, mutation_id),
    FOREIGN KEY (account_id, revision_id) REFERENCES reading_states(account_id, revision_id) ON DELETE CASCADE
);
CREATE INDEX reading_mutations_version ON reading_mutations(account_id, revision_id, applied_version);
