CREATE TABLE correction_proposals (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) REFERENCES accounts(id) ON DELETE SET NULL,
    work_id VARCHAR(120) NOT NULL REFERENCES works(id),
    work_title TEXT NOT NULL,
    base_revision VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    previous_values TEXT NOT NULL,
    proposed_changes TEXT NOT NULL,
    reason TEXT NOT NULL,
    evidence_snapshot TEXT NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('pending', 'approved', 'rejected')),
    review_note TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    reviewed_at TIMESTAMP WITH TIME ZONE,
    UNIQUE(account_id, idempotency_key),
    CHECK ((status = 'pending' AND review_note IS NULL AND reviewed_at IS NULL)
        OR (status IN ('approved', 'rejected') AND review_note IS NOT NULL AND reviewed_at IS NOT NULL))
);
CREATE INDEX correction_proposals_owner ON correction_proposals(account_id, created_at, id);
CREATE INDEX correction_proposals_queue ON correction_proposals(status, created_at, id);

-- Separate immutable public snapshots make the publication boundary explicit.
-- Reader reasons, reviewer notes, account identity and credentials never enter this table.
CREATE TABLE catalogue_changes (
    id VARCHAR(36) PRIMARY KEY REFERENCES correction_proposals(id),
    work_id VARCHAR(120) NOT NULL REFERENCES works(id),
    previous_values TEXT NOT NULL,
    applied_changes TEXT NOT NULL,
    evidence_snapshot TEXT NOT NULL,
    reviewed_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX catalogue_changes_work ON catalogue_changes(work_id, reviewed_at, id);
