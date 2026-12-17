ALTER TABLE recording_service.outbox ADD COLUMN published_at TIMESTAMPTZ;

CREATE INDEX outbox_unpublished_seq ON recording_service.outbox (seq)
    WHERE published_at IS NULL;
