ALTER TABLE recording_service.contributions ADD COLUMN contributor_name TEXT;

CREATE TABLE recording_service.outbox (
  seq BIGSERIAL PRIMARY KEY,
  event_id UUID NOT NULL UNIQUE,
  type TEXT NOT NULL,
  aggregate_id UUID NOT NULL,
  payload JSONB NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

DO $$
DECLARE
  contribution recording_service.contributions%ROWTYPE;
  take recording_service.takes%ROWTYPE;
BEGIN
  -- Ensure JSON timestamps use a UTC offset regardless of the database session time zone.
  PERFORM set_config('TimeZone', 'UTC', true);

  FOR contribution IN SELECT * FROM recording_service.contributions ORDER BY created_at, public_code LOOP
    INSERT INTO recording_service.outbox (event_id, type, aggregate_id, payload, created_at)
    VALUES (gen_random_uuid(), 'ContributionAnnounced', contribution.id, jsonb_build_object(
      'id', contribution.id,
      'publicCode', contribution.public_code,
      'contributorId', contribution.contributor_id,
      'contributorName', NULL,
      'kind', contribution.kind,
      'nahuatlText', contribution.nahuatl_text,
      'spanishText', contribution.spanish_text,
      'translationState', contribution.translation_state,
      'knownWord', contribution.known_word,
      'knownWordMeaning', contribution.known_word_meaning,
      'categoryCode', contribution.category_code,
      'variantCode', contribution.variant_code,
      'notes', contribution.notes,
      'recordedAt', contribution.recorded_at,
      'createdAt', contribution.created_at
    ), contribution.created_at);

    FOR take IN SELECT * FROM recording_service.takes WHERE contribution_id = contribution.id ORDER BY number LOOP
      INSERT INTO recording_service.outbox (event_id, type, aggregate_id, payload, created_at)
      VALUES (gen_random_uuid(), 'TakeStored', contribution.id, jsonb_build_object(
        'contributionId', contribution.id,
        'number', take.number,
        'style', take.style,
        'durationMs', take.duration_ms,
        'sha256', encode(take.sha256, 'hex'),
        'sizeBytes', take.size_bytes,
        'sampleRate', take.sample_rate,
        'peakDbfs', take.peak_dbfs,
        'clipped', take.clipped,
        'uploadedAt', take.uploaded_at
      ), take.uploaded_at);
    END LOOP;

    IF contribution.status <> 'RECEIVING' THEN
      INSERT INTO recording_service.outbox (event_id, type, aggregate_id, payload, created_at)
      VALUES (gen_random_uuid(), 'ContributionSubmitted', contribution.id, jsonb_build_object(
        'contributionId', contribution.id,
        'submittedAt', contribution.updated_at,
        'version', contribution.version
      ), contribution.updated_at);
    END IF;
  END LOOP;
END $$;
