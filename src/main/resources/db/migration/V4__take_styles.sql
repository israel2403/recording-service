-- How the contributor was asked to say each take. The order is fixed:
-- take 1 normal, take 2 slower, take 3 expressive.
ALTER TABLE recording_service.takes ADD COLUMN style TEXT;

-- Takes stored before styles existed follow that same order.
UPDATE recording_service.takes
SET style = CASE number WHEN 1 THEN 'NORMAL' WHEN 2 THEN 'SLOWER' ELSE 'EXPRESSIVE' END;

ALTER TABLE recording_service.takes
  ALTER COLUMN style SET NOT NULL,
  ADD CONSTRAINT takes_style_check CHECK (style IN ('NORMAL', 'SLOWER', 'EXPRESSIVE'));
