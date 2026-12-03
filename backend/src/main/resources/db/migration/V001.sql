CREATE TABLE IF NOT EXISTS cabin_record (
  kind VARCHAR(32) NOT NULL,
  record_id VARCHAR(180) NOT NULL,
  bucket VARCHAR(180) NOT NULL,
  payload LONGTEXT NOT NULL,
  PRIMARY KEY (kind, record_id),
  INDEX cabin_bucket (kind, bucket)
);
CREATE TABLE IF NOT EXISTS cabin_lock (
  lock_id INTEGER PRIMARY KEY
);
INSERT INTO cabin_lock (lock_id)
SELECT 1 WHERE NOT EXISTS (SELECT 1 FROM cabin_lock WHERE lock_id = 1);
