-- Alignment rows are retained across resets. The original machine text stays in translation_segments.
CREATE TABLE translation_alignments (
    job_id VARCHAR(36) NOT NULL REFERENCES translation_jobs(id) ON DELETE CASCADE,
    version BIGINT NOT NULL CHECK (version > 0),
    alignment_id VARCHAR(36) NOT NULL UNIQUE,
    first_source INTEGER NOT NULL,
    last_source INTEGER NOT NULL CHECK(last_source >= first_source),
    first_target INTEGER,
    last_target INTEGER,
    first_affected INTEGER NOT NULL,
    last_affected INTEGER NOT NULL CHECK (last_affected >= first_affected),
    active BOOLEAN NOT NULL,
    is_reset BOOLEAN NOT NULL,
    PRIMARY KEY(job_id,version),
    CHECK ((first_target IS NULL AND last_target IS NULL) OR
           (first_target IS NOT NULL AND last_target IS NOT NULL AND first_target<=last_target))
);
CREATE INDEX translation_alignment_lookup ON translation_alignments(job_id,active,first_affected,last_affected);

CREATE TABLE translation_revisions (
    job_id VARCHAR(36) NOT NULL,
    ordinal INTEGER NOT NULL,
    version BIGINT NOT NULL CHECK (version > 0),
    encrypted_state BYTEA NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(job_id,ordinal,version),
    FOREIGN KEY(job_id,ordinal) REFERENCES translation_segments(job_id,ordinal) ON DELETE CASCADE
);
