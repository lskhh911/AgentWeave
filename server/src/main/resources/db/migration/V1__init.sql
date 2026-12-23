CREATE TABLE aw_request (
  owner_id BIGINT NOT NULL,
  operation VARCHAR(120) NOT NULL,
  idem_key VARCHAR(80) NOT NULL,
  body_hash CHAR(64) NOT NULL,
  response_json JSON NULL,
  PRIMARY KEY (owner_id, operation, idem_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE aw_session (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  title VARCHAR(160) NOT NULL,
  revision BIGINT NOT NULL DEFAULT 0,
  active_task_id BIGINT NULL,
  KEY ix_owner (owner_id, id)
) ENGINE=InnoDB;

CREATE TABLE aw_run (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  owner_id BIGINT NOT NULL,
  dataset_id VARCHAR(120) NOT NULL,
  snapshot JSON NOT NULL,
  concurrency_limit INT NOT NULL,
  state VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
  KEY ix_run_owner (owner_id, id)
) ENGINE=InnoDB;

CREATE TABLE aw_task (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  mode VARCHAR(16) NOT NULL,
  session_id BIGINT NULL,
  run_id BIGINT NULL,
  external_id VARCHAR(100) NOT NULL,
  input_json JSON NOT NULL,
  state VARCHAR(24) NOT NULL DEFAULT 'PENDING',
  dispatch_no INT NOT NULL DEFAULT 1,
  lease_version BIGINT NOT NULL DEFAULT 0,
  lease_owner VARCHAR(64) NULL,
  lease_until DATETIME(3) NULL,
  next_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  last_event BIGINT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_run_item (run_id, external_id),
  UNIQUE KEY uk_session_msg (session_id, external_id),
  KEY ix_due (state, next_at, id),
  KEY ix_expiry (state, lease_until, id),
  KEY ix_progress (run_id, state, id),
  FOREIGN KEY (session_id) REFERENCES aw_session(id),
  FOREIGN KEY (run_id) REFERENCES aw_run(id),
  CHECK ((mode='CHAT' AND session_id IS NOT NULL AND run_id IS NULL)
      OR (mode='BENCHMARK' AND run_id IS NOT NULL AND session_id IS NULL))
) ENGINE=InnoDB;

CREATE TABLE aw_message (
  session_id BIGINT NOT NULL,
  seq_no BIGINT NOT NULL,
  task_id BIGINT NOT NULL,
  speaker VARCHAR(16) NOT NULL,
  content MEDIUMTEXT NOT NULL,
  PRIMARY KEY (session_id, seq_no),
  UNIQUE KEY uk_turn (task_id, speaker),
  FOREIGN KEY (session_id) REFERENCES aw_session(id),
  FOREIGN KEY (task_id) REFERENCES aw_task(id)
) ENGINE=InnoDB;

CREATE TABLE aw_outbox (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_id BIGINT NOT NULL,
  dispatch_no INT NOT NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'NEW',
  available_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  claim_token CHAR(36) NULL,
  UNIQUE KEY uk_dispatch (task_id, dispatch_no),
  KEY ix_publish (state, available_at, id),
  FOREIGN KEY (task_id) REFERENCES aw_task(id)
) ENGINE=InnoDB;

CREATE TABLE aw_attempt (
  task_id BIGINT NOT NULL,
  lease_version BIGINT NOT NULL,
  worker_id VARCHAR(64) NOT NULL,
  state VARCHAR(24) NOT NULL,
  started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  ended_at DATETIME(3) NULL,
  reason VARCHAR(128) NULL,
  PRIMARY KEY (task_id, lease_version),
  FOREIGN KEY (task_id) REFERENCES aw_task(id)
) ENGINE=InnoDB;

CREATE TABLE aw_event (
  task_id BIGINT NOT NULL,
  event_no BIGINT NOT NULL,
  lease_version BIGINT NOT NULL,
  engine_seq BIGINT NULL,
  kind VARCHAR(48) NOT NULL,
  payload JSON NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (task_id, event_no),
  UNIQUE KEY uk_engine_event (task_id, lease_version, engine_seq),
  FOREIGN KEY (task_id) REFERENCES aw_task(id)
) ENGINE=InnoDB;

CREATE TABLE aw_result (
  task_id BIGINT PRIMARY KEY,
  lease_version BIGINT NOT NULL,
  outcome VARCHAR(20) NOT NULL,
  answer MEDIUMTEXT NULL,
  detail JSON NOT NULL,
  finished_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  FOREIGN KEY (task_id, lease_version) REFERENCES aw_attempt(task_id, lease_version)
) ENGINE=InnoDB;

CREATE TABLE aw_score (
  task_id BIGINT PRIMARY KEY,
  expected MEDIUMTEXT NOT NULL,
  state VARCHAR(20) NOT NULL DEFAULT 'WAITING',
  strict_score TINYINT NULL,
  project_score TINYINT NULL,
  audit_json JSON NULL,
  KEY ix_score (state, task_id),
  FOREIGN KEY (task_id) REFERENCES aw_task(id)
) ENGINE=InnoDB;