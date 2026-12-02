-- Keep invitations tied to one room across rematches and opening cancellations.
SET @room_root_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 't_avalon_game' AND column_name = 'room_root_id'
), 'SELECT 1', 'ALTER TABLE t_avalon_game ADD COLUMN room_root_id BIGINT NULL');
PREPARE room_root_stmt FROM @room_root_ddl;
EXECUTE room_root_stmt;
DEALLOCATE PREPARE room_root_stmt;

SET @room_root_index_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.statistics
  WHERE table_schema = DATABASE() AND table_name = 't_avalon_game' AND index_name = 'idx_avalon_room_lineage'
), 'SELECT 1', 'CREATE INDEX idx_avalon_room_lineage ON t_avalon_game (room_root_id, id)');
PREPARE room_root_index_stmt FROM @room_root_index_ddl;
EXECUTE room_root_index_stmt;
DEALLOCATE PREPARE room_root_index_stmt;
