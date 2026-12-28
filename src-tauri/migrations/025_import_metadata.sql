-- The cached image can disappear independently of the library database.
ALTER TABLE works ADD COLUMN metadata_cover_url TEXT;

-- Older ASMR.one imports kept only covers/asmr_<site id>.jpg. Reconstruct
-- the public image endpoint only if the name agrees with the entire RJ code.
-- Other store codes do not necessarily use the same numeric ID on the site.
UPDATE works
SET metadata_cover_url = rtrim(coalesce(
        (SELECT value_json FROM app_settings WHERE key='api_base_url'
         AND (value_json LIKE 'https://%' OR value_json LIKE 'http://%')),
        'https://api.asmr-200.com'), '/')
        || '/api/cover/' || ltrim(substr(rj_code,3),'0') || '.jpg?type=main',
    metadata_provider = 'asmr_one'
WHERE metadata_provider IN ('', 'asmr_one')
  AND upper(substr(rj_code,1,2))='RJ' AND length(rj_code) BETWEEN 8 AND 10
  AND substr(rj_code,3) NOT GLOB '*[^0-9]*' AND ltrim(substr(rj_code,3),'0') <> ''
  AND replace(cover_ref, char(92), '/') GLOB '*/covers/asmr_' || ltrim(substr(rj_code,3),'0') || '.jpg'
  AND EXISTS (SELECT 1 FROM library_entries e WHERE e.work_id=works.id)
  AND (metadata_provider='asmr_one' OR NOT EXISTS (SELECT 1 FROM work_sources s WHERE s.work_id=works.id));

-- A catalog card or a media tree can be older than an imported work's
-- synchronized display fields. Keep using the tree for playback and downloads.
CREATE VIEW synced_imports AS
SELECT w.id FROM works w
WHERE w.metadata_provider <> ''
  AND EXISTS (SELECT 1 FROM library_entries e WHERE e.work_id=w.id);

CREATE VIEW display_work_sources AS
SELECT s.* FROM work_sources s
WHERE NOT EXISTS (SELECT 1 FROM synced_imports i WHERE i.id=s.work_id);
