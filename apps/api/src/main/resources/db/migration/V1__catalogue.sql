CREATE TABLE catalogue_lock (id INTEGER PRIMARY KEY);
INSERT INTO catalogue_lock(id) VALUES (1);

CREATE TABLE catalogue_metadata (name VARCHAR(100) PRIMARY KEY, data_value TEXT NOT NULL);

CREATE TABLE sources (
  id VARCHAR(120) PRIMARY KEY, title TEXT NOT NULL, url TEXT NOT NULL,
  source_type VARCHAR(30) NOT NULL, checked_at VARCHAR(10) NOT NULL,
  metadata_allowed BOOLEAN NOT NULL, embedding_allowed BOOLEAN NOT NULL,
  llm_context_allowed BOOLEAN NOT NULL, full_text_allowed BOOLEAN NOT NULL, notes TEXT NOT NULL
);
CREATE TABLE entities (
  id VARCHAR(120) PRIMARY KEY, name TEXT NOT NULL, english_name TEXT NOT NULL, entity_type VARCHAR(20) NOT NULL
);
CREATE TABLE entity_aliases (
  entity_id VARCHAR(120) REFERENCES entities(id) ON DELETE CASCADE,
  alias TEXT NOT NULL, alias_normalized TEXT NOT NULL, PRIMARY KEY(entity_id, alias)
);
CREATE TABLE entity_categories (
  entity_id VARCHAR(120) REFERENCES entities(id) ON DELETE CASCADE,
  category VARCHAR(16) NOT NULL, PRIMARY KEY(entity_id, category)
);
CREATE TABLE works (
  id VARCHAR(120) PRIMARY KEY, title TEXT NOT NULL, chinese_title TEXT,
  chinese_title_status VARCHAR(20) NOT NULL, category VARCHAR(16) NOT NULL,
  author TEXT NOT NULL, series TEXT, sequence_number DOUBLE PRECISION,
  kind VARCHAR(20) NOT NULL, publication_year INTEGER, intro TEXT NOT NULL,
  intro_status VARCHAR(20) NOT NULL, verified_chinese BOOLEAN NOT NULL,
  site_readable BOOLEAN NOT NULL, content_hash VARCHAR(64) NOT NULL
);
CREATE INDEX idx_works_category ON works(category, id);
CREATE INDEX idx_works_chinese ON works(verified_chinese, id);
CREATE TABLE work_aliases (
  work_id VARCHAR(120) REFERENCES works(id) ON DELETE CASCADE,
  alias TEXT NOT NULL, alias_normalized TEXT NOT NULL, PRIMARY KEY(work_id, alias)
);
CREATE TABLE work_sources (
  work_id VARCHAR(120) REFERENCES works(id) ON DELETE CASCADE,
  source_id VARCHAR(120) REFERENCES sources(id), PRIMARY KEY(work_id, source_id)
);
CREATE TABLE work_entities (
  work_id VARCHAR(120) REFERENCES works(id) ON DELETE CASCADE,
  entity_id VARCHAR(120) REFERENCES entities(id), role VARCHAR(24) NOT NULL,
  review_status VARCHAR(24) NOT NULL, PRIMARY KEY(work_id, entity_id)
);
CREATE INDEX idx_work_entities_entity ON work_entities(entity_id, work_id);
CREATE TABLE relation_evidence (
  work_id VARCHAR(120) NOT NULL, entity_id VARCHAR(120) NOT NULL,
  source_id VARCHAR(120) REFERENCES sources(id),
  PRIMARY KEY(work_id, entity_id, source_id),
  FOREIGN KEY(work_id, entity_id) REFERENCES work_entities(work_id, entity_id) ON DELETE CASCADE
);
CREATE TABLE editions (
  id VARCHAR(120) PRIMARY KEY, work_id VARCHAR(120) NOT NULL REFERENCES works(id) ON DELETE CASCADE,
  language VARCHAR(16) NOT NULL, title TEXT NOT NULL, publisher TEXT, translator TEXT,
  isbn VARCHAR(30), verification VARCHAR(20) NOT NULL, access VARCHAR(20) NOT NULL, url TEXT
);
CREATE INDEX idx_editions_work ON editions(work_id);
CREATE TABLE edition_sources (
  edition_id VARCHAR(120) REFERENCES editions(id) ON DELETE CASCADE,
  source_id VARCHAR(120) REFERENCES sources(id), PRIMARY KEY(edition_id, source_id)
);
CREATE TABLE import_jobs (
  job_id VARCHAR(36) PRIMARY KEY, idempotency_key VARCHAR(160) NOT NULL UNIQUE,
  content_hash VARCHAR(64) NOT NULL, dataset_version VARCHAR(100) NOT NULL,
  status VARCHAR(20) NOT NULL, created_count INTEGER NOT NULL, updated_count INTEGER NOT NULL,
  unchanged_count INTEGER NOT NULL, completed_at TIMESTAMP WITH TIME ZONE NOT NULL
);
