CREATE TABLE aw_slot (
  scope_id VARCHAR(64) NOT NULL,
  slot_no INT NOT NULL,
  task_id BIGINT NULL,
  lease_version BIGINT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (scope_id, slot_no),
  KEY ix_slot_task (task_id, lease_version),
  FOREIGN KEY (task_id) REFERENCES aw_task(id)
) ENGINE=InnoDB;

-- 预置平台全局资源隔离槽位：给 Chat 保底 2 格，给 Benchmark 全局限制 3 格
INSERT INTO aw_slot (scope_id, slot_no) VALUES
  ('CHAT:GLOBAL', 1),
  ('CHAT:GLOBAL', 2),
  ('BENCHMARK:GLOBAL', 1),
  ('BENCHMARK:GLOBAL', 2),
  ('BENCHMARK:GLOBAL', 3);