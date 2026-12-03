-- Existing ballots are ordinary votes, including unanimous ones.
SET @forced_proposal_ddl = IF(EXISTS (
  SELECT 1 FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 't_avalon_proposal' AND column_name = 'forced_approved'
), 'SELECT 1', 'ALTER TABLE t_avalon_proposal ADD COLUMN forced_approved TINYINT(1) NOT NULL DEFAULT 0');
PREPARE forced_proposal_stmt FROM @forced_proposal_ddl;
EXECUTE forced_proposal_stmt;
DEALLOCATE PREPARE forced_proposal_stmt;
