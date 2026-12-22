-- Existing decisions have no recorded content hashes. Keep the latest row
-- for each pair, but do not treat legacy decisions as verified.
ALTER TABLE change_acknowledgments ADD COLUMN pair_key VARCHAR(64);
ALTER TABLE change_acknowledgments ADD COLUMN left_sha256 VARCHAR(64);
ALTER TABLE change_acknowledgments ADD COLUMN right_sha256 VARCHAR(64);

DELETE FROM change_acknowledgments WHERE left_id IS NULL AND right_id IS NULL;
UPDATE change_acknowledgments SET pair_key =
    COALESCE(CAST(left_id AS VARCHAR), 'null') || ':' || COALESCE(CAST(right_id AS VARCHAR), 'null');
DELETE FROM change_acknowledgments WHERE id NOT IN
    (SELECT MAX(id) FROM change_acknowledgments GROUP BY pair_key);
ALTER TABLE change_acknowledgments ALTER COLUMN pair_key SET NOT NULL;
ALTER TABLE change_acknowledgments ADD CONSTRAINT uq_review_pair UNIQUE (pair_key);
ALTER TABLE change_acknowledgments ADD CONSTRAINT ck_review_has_side CHECK (left_id IS NOT NULL OR right_id IS NOT NULL);
