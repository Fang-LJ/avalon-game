-- Existing V2 databases: apply once before upgrading the backend.
-- Some installations already persist vote_mode. Keep their existing values.
SET @vote_mode_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 't_avalon_game' AND column_name = 'vote_mode'
), 'SELECT 1', 'ALTER TABLE t_avalon_game ADD COLUMN vote_mode VARCHAR(8) NOT NULL DEFAULT ''OPEN''');
PREPARE vote_mode_stmt FROM @vote_mode_ddl;
EXECUTE vote_mode_stmt;
DEALLOCATE PREPARE vote_mode_stmt;

ALTER TABLE t_avalon_game
  ADD COLUMN max_rejections TINYINT NOT NULL DEFAULT 5,
  ADD COLUMN leader_mode VARCHAR(12) NOT NULL DEFAULT 'SEQUENTIAL',
  ADD COLUMN leader_order_json JSON NULL;
