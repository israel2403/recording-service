CREATE TABLE recording_service.categories (
  code VARCHAR(64) PRIMARY KEY,
  label_es TEXT NOT NULL,
  sort_order INT NOT NULL,
  active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE recording_service.variants (
  code VARCHAR(64) PRIMARY KEY,
  label_es TEXT NOT NULL,
  region TEXT,
  sort_order INT NOT NULL,
  active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE SEQUENCE recording_service.public_code_seq AS BIGINT;

CREATE TABLE recording_service.contributions (
  id UUID PRIMARY KEY,
  contributor_id UUID NOT NULL,
  public_code BIGINT UNIQUE NOT NULL DEFAULT nextval('recording_service.public_code_seq'),
  kind TEXT NOT NULL CHECK (kind IN ('WORD', 'PHRASE')),
  nahuatl_text TEXT NOT NULL,
  nahuatl_normalized TEXT NOT NULL,
  translation_state TEXT NOT NULL CHECK (translation_state IN ('COMPLETE', 'PARTIAL', 'PENDING')),
  spanish_text TEXT,
  known_word TEXT,
  known_word_meaning TEXT,
  category_code VARCHAR(64) NOT NULL REFERENCES recording_service.categories(code),
  variant_code VARCHAR(64) NOT NULL REFERENCES recording_service.variants(code),
  notes TEXT,
  recorded_at TIMESTAMPTZ,
  device_info TEXT,
  status TEXT NOT NULL DEFAULT 'RECEIVING'
    CHECK (status IN ('RECEIVING', 'SUBMITTED', 'IN_REVIEW', 'APPROVED', 'REJECTED', 'CORRECTION_REQUESTED')),
  version INT NOT NULL DEFAULT 0 CHECK (version >= 0),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (contributor_id, nahuatl_normalized, variant_code)
);

CREATE TABLE recording_service.takes (
  contribution_id UUID NOT NULL REFERENCES recording_service.contributions(id) ON DELETE CASCADE,
  number SMALLINT NOT NULL CHECK (number BETWEEN 1 AND 3),
  sha256 BYTEA NOT NULL CHECK (octet_length(sha256) = 32),
  size_bytes BIGINT NOT NULL CHECK (size_bytes BETWEEN 1 AND 8388608),
  duration_ms BIGINT NOT NULL CHECK (duration_ms BETWEEN 300 AND 30500),
  sample_rate INT NOT NULL CHECK (sample_rate IN (44100, 48000)),
  peak_dbfs DOUBLE PRECISION NOT NULL,
  clipped BOOLEAN NOT NULL,
  uploaded_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (contribution_id, number),
  UNIQUE (contribution_id, sha256)
);

-- Events are retained after an abandoned draft is deleted.
CREATE TABLE recording_service.contribution_events (
  id UUID PRIMARY KEY,
  contribution_id UUID NOT NULL,
  type TEXT NOT NULL,
  actor_id UUID NOT NULL,
  payload JSONB NOT NULL DEFAULT '{}'::jsonb,
  occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX contribution_events_history ON recording_service.contribution_events (contribution_id, occurred_at);
