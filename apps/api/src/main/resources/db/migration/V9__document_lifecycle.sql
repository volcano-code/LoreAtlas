-- The receipt survives physical removal, without retaining names, hashes or text.
CREATE TABLE document_purges (
    purge_id VARCHAR(36) PRIMARY KEY,
    revision_id VARCHAR(36) NOT NULL UNIQUE,
    owner_account_id VARCHAR(36) REFERENCES accounts(id) ON DELETE CASCADE,
    requested_at TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at TIMESTAMP WITH TIME ZONE
);
CREATE INDEX document_purges_pending ON document_purges(completed_at, requested_at);
