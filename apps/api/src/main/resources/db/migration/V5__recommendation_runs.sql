-- Queue state, private execution snapshots and ordered progress survive process restarts.
-- There is intentionally no foreign key from historical result JSON to today's catalogue.
CREATE TABLE recommendation_dispatch_lock (id INTEGER PRIMARY KEY);
INSERT INTO recommendation_dispatch_lock(id) VALUES (1);

CREATE TABLE recommendation_runs (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    request_json TEXT NOT NULL,
    exclusions_json TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('queued','running','succeeded','failed','cancelled','interrupted')),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    started_at TIMESTAMP WITH TIME ZONE,
    finished_at TIMESTAMP WITH TIME ZONE,
    worker_id VARCHAR(36),
    claim_deadline TIMESTAMP WITH TIME ZONE,
    last_sequence INTEGER NOT NULL DEFAULT 0 CHECK (last_sequence BETWEEN 0 AND 40),
    result_json TEXT,
    error_code VARCHAR(64),
    error_message VARCHAR(300),
    UNIQUE(account_id,idempotency_key)
);
CREATE INDEX recommendation_runs_owner ON recommendation_runs(account_id,created_at,id);
CREATE INDEX recommendation_runs_queue ON recommendation_runs(status,created_at,id);
CREATE INDEX recommendation_runs_claim ON recommendation_runs(worker_id,claim_deadline);

CREATE TABLE recommendation_run_events (
    run_id VARCHAR(36) NOT NULL REFERENCES recommendation_runs(id) ON DELETE CASCADE,
    sequence INTEGER NOT NULL CHECK (sequence BETWEEN 1 AND 40),
    event_type VARCHAR(16) NOT NULL CHECK (event_type IN ('accepted','started','trace','terminal')),
    data_json TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY(run_id,sequence)
);
