-- Private files need not correspond to a published edition. A public revision
-- still requires all of its original catalogue identity fields.
ALTER TABLE document_revisions ALTER COLUMN work_id DROP NOT NULL;
ALTER TABLE document_revisions ALTER COLUMN edition_id DROP NOT NULL;
ALTER TABLE document_revisions ALTER COLUMN edition_language DROP NOT NULL;
ALTER TABLE document_revisions ALTER COLUMN edition_title DROP NOT NULL;
ALTER TABLE document_revisions ADD CONSTRAINT revision_binding CHECK (
    (work_id IS NOT NULL AND edition_id IS NOT NULL AND edition_language IS NOT NULL AND edition_title IS NOT NULL)
    OR (owner_account_id IS NOT NULL AND work_id IS NULL AND edition_id IS NULL AND edition_language IS NULL
        AND edition_title IS NULL AND edition_isbn IS NULL AND edition_publisher IS NULL AND edition_translator IS NULL)
);

-- A null owner is reserved for the separately authenticated licensed collection.
-- Each encrypted value contains a 12-byte nonce followed by ciphertext and tag.
CREATE TABLE document_uploads (
    id VARCHAR(36) PRIMARY KEY,
    owner_account_id VARCHAR(36) REFERENCES accounts(id) ON DELETE CASCADE,
    encrypted_title BYTEA NOT NULL,
    format VARCHAR(4) NOT NULL CHECK (format IN ('txt','epub','pdf')),
    byte_length INTEGER NOT NULL CHECK (byte_length BETWEEN 1 AND 104857600),
    content_sha256 VARCHAR(64) NOT NULL,
    work_id VARCHAR(120),
    edition_id VARCHAR(120),
    edition_identity VARCHAR(64),
    evidence_ref VARCHAR(128) NOT NULL,
    grant_expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE,
    revision_id VARCHAR(36) UNIQUE REFERENCES document_revisions(id) ON DELETE CASCADE,
    encrypted_manifest BYTEA,
    CHECK ((work_id IS NOT NULL AND edition_id IS NOT NULL AND edition_identity IS NOT NULL)
        OR (owner_account_id IS NOT NULL AND work_id IS NULL AND edition_id IS NULL AND edition_identity IS NULL)),
    CHECK ((revision_id IS NULL AND encrypted_manifest IS NULL AND expires_at IS NOT NULL)
        OR (revision_id IS NOT NULL AND encrypted_manifest IS NOT NULL AND expires_at IS NULL)),
    UNIQUE (owner_account_id, content_sha256)
);
CREATE INDEX document_uploads_expiry ON document_uploads(expires_at);
CREATE INDEX document_uploads_work ON document_uploads(work_id, owner_account_id);

CREATE TABLE document_upload_parts (
    upload_id VARCHAR(36) NOT NULL REFERENCES document_uploads(id) ON DELETE CASCADE,
    part_number INTEGER NOT NULL CHECK (part_number BETWEEN 0 AND 99),
    part_sha256 VARCHAR(64) NOT NULL,
    encrypted_bytes BYTEA NOT NULL CHECK (OCTET_LENGTH(encrypted_bytes) BETWEEN 29 AND 1048604),
    PRIMARY KEY (upload_id, part_number)
);
