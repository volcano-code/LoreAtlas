CREATE TABLE accounts (
    id VARCHAR(36) PRIMARY KEY,
    username VARCHAR(32) NOT NULL UNIQUE,
    display_name VARCHAR(80) NOT NULL,
    password_hash VARCHAR(256) NOT NULL,
    shelf_revision BIGINT NOT NULL DEFAULT 0 CHECK (shelf_revision >= 0),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE account_sessions (
    token_hash VARCHAR(64) PRIMARY KEY,
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    csrf_token VARCHAR(43) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CHECK (expires_at > created_at)
);
CREATE INDEX account_sessions_account ON account_sessions(account_id);
CREATE INDEX account_sessions_expiry ON account_sessions(expires_at);

CREATE TABLE bookshelf_items (
    account_id VARCHAR(36) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    work_id VARCHAR(120) NOT NULL REFERENCES works(id) ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL CHECK (status IN ('want', 'reading', 'read')),
    version BIGINT NOT NULL CHECK (version > 0),
    added_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (account_id, work_id)
);
CREATE INDEX bookshelf_items_read ON bookshelf_items(account_id, status, work_id);

-- A short shared lock makes the portable H2/PostgreSQL limiter atomic across API instances.
CREATE TABLE auth_rate_lock (id INTEGER PRIMARY KEY);
INSERT INTO auth_rate_lock(id) VALUES (1);
CREATE TABLE auth_rate_buckets (
    bucket_key VARCHAR(80) PRIMARY KEY,
    attempts INTEGER NOT NULL CHECK (attempts > 0),
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX auth_rate_buckets_expiry ON auth_rate_buckets(expires_at);
