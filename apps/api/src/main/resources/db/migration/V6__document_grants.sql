-- Imports replace all editions of a work inside one transaction. Keep the
-- binding here and verify it against the live edition on every authorization.
CREATE TABLE document_revisions (
    id VARCHAR(36) PRIMARY KEY,
    work_id VARCHAR(120) NOT NULL REFERENCES works(id) ON DELETE CASCADE,
    edition_id VARCHAR(120) NOT NULL,
    edition_language VARCHAR(16) NOT NULL,
    edition_isbn VARCHAR(30),
    edition_title TEXT NOT NULL,
    edition_publisher TEXT,
    edition_translator TEXT,
    owner_account_id VARCHAR(36) REFERENCES accounts(id) ON DELETE CASCADE,
    content_sha256 VARCHAR(64) NOT NULL CHECK (CHAR_LENGTH(content_sha256) = 64),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX document_revisions_work ON document_revisions(work_id, edition_id);
CREATE INDEX document_revisions_owner ON document_revisions(owner_account_id);

-- OWNER refers only to the private revision owner. An ACCOUNT grant always
-- names a single subject. On account deletion it cannot turn into PUBLIC.
CREATE TABLE document_grants (
    id VARCHAR(36) PRIMARY KEY,
    revision_id VARCHAR(36) NOT NULL REFERENCES document_revisions(id) ON DELETE CASCADE,
    scope VARCHAR(16) NOT NULL CHECK (scope IN ('OWNER', 'ACCOUNT', 'PUBLIC')),
    account_id VARCHAR(36) REFERENCES accounts(id) ON DELETE CASCADE,
    -- A negated class also rejects trailing newlines regardless of regex end-anchor semantics.
    evidence_ref VARCHAR(128) NOT NULL CHECK (
        REGEXP_LIKE(evidence_ref, '^[A-Za-z0-9]')
        AND NOT REGEXP_LIKE(evidence_ref, '[^A-Za-z0-9._:-]')),
    destination VARCHAR(120),
    granted_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL CHECK (expires_at > granted_at),
    revoked_at TIMESTAMP WITH TIME ZONE,
    CHECK ((scope = 'ACCOUNT' AND account_id IS NOT NULL)
        OR (scope IN ('OWNER', 'PUBLIC') AND account_id IS NULL))
);
CREATE INDEX document_grants_revision ON document_grants(revision_id, scope, account_id);
CREATE INDEX document_grants_account ON document_grants(account_id);

CREATE TABLE document_grant_uses (
    grant_id VARCHAR(36) NOT NULL REFERENCES document_grants(id) ON DELETE CASCADE,
    use_name VARCHAR(16) NOT NULL CHECK (use_name IN
        ('read', 'host', 'sync', 'ocr', 'translate', 'sendExternal', 'embed', 'context', 'export')),
    PRIMARY KEY (grant_id, use_name)
);
