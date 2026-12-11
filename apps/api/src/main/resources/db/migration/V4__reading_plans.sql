-- Immutable bibliographic snapshots belong to an account, not to the current catalogue rows.
-- A catalogue correction or a removed source must not rewrite a saved historical plan.
CREATE TABLE reading_plans (
    id VARCHAR(36) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    route_id VARCHAR(120) NOT NULL,
    target_work_id VARCHAR(120) NOT NULL,
    chinese_only BOOLEAN NOT NULL,
    route_revision VARCHAR(64) NOT NULL,
    snapshot_json TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    UNIQUE(account_id, route_id, target_work_id, chinese_only, route_revision)
);
CREATE INDEX reading_plans_owner ON reading_plans(account_id, created_at, id);
