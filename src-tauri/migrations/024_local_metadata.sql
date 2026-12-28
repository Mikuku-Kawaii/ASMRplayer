-- Display credits separately from the circle. A metadata lookup does not
-- establish a playable work_sources or media_sources identity.
ALTER TABLE works ADD COLUMN authors TEXT NOT NULL DEFAULT '';
ALTER TABLE works ADD COLUMN metadata_provider TEXT NOT NULL DEFAULT '';
