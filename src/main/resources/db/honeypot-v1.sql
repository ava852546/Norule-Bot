CREATE TABLE IF NOT EXISTS web_honeypot_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT, occurred INTEGER NOT NULL, ip TEXT NOT NULL, verified INTEGER NOT NULL,
  method TEXT NOT NULL, path TEXT NOT NULL, rule TEXT NOT NULL, score INTEGER NOT NULL,
  total INTEGER NOT NULL, action TEXT NOT NULL, drop_listed INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS web_honeypot_event_time ON web_honeypot_events(occurred);
CREATE INDEX IF NOT EXISTS web_honeypot_event_ip ON web_honeypot_events(ip, occurred);
CREATE INDEX IF NOT EXISTS web_honeypot_event_rule ON web_honeypot_events(rule, occurred);
CREATE TABLE IF NOT EXISTS web_honeypot_risk_scores (
  ip TEXT NOT NULL, verified INTEGER NOT NULL, fingerprint TEXT NOT NULL, occurred INTEGER NOT NULL, score INTEGER NOT NULL,
  PRIMARY KEY(ip, verified, fingerprint)
);
CREATE INDEX IF NOT EXISTS web_honeypot_risk_time ON web_honeypot_risk_scores(occurred);
CREATE TABLE IF NOT EXISTS web_honeypot_blocks (
  id TEXT PRIMARY KEY, ip TEXT NOT NULL, zone TEXT NOT NULL, ruleset TEXT NOT NULL DEFAULT '',
  expression TEXT NOT NULL, remote_id TEXT NOT NULL DEFAULT '', source TEXT NOT NULL,
  reason TEXT NOT NULL, event_id INTEGER, created INTEGER NOT NULL, expires INTEGER NOT NULL,
  changed INTEGER NOT NULL, state TEXT NOT NULL, confirmed INTEGER NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0,
  retry_at INTEGER NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX IF NOT EXISTS web_honeypot_block_ip ON web_honeypot_blocks(ip)
  WHERE state IN ('pending', 'active', 'removing', 'ownership_lost', 'review');
CREATE INDEX IF NOT EXISTS web_honeypot_block_state ON web_honeypot_blocks(state, retry_at, expires);
CREATE INDEX IF NOT EXISTS web_honeypot_block_created ON web_honeypot_blocks(created);
CREATE INDEX IF NOT EXISTS web_honeypot_block_confirmed ON web_honeypot_blocks(confirmed);
CREATE TABLE IF NOT EXISTS web_honeypot_whitelist (
  network TEXT PRIMARY KEY
);
CREATE TABLE IF NOT EXISTS web_honeypot_audit_logs (
  id INTEGER PRIMARY KEY, occurred INTEGER NOT NULL, actor TEXT NOT NULL, operation TEXT NOT NULL,
  target TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS web_honeypot_audit_time ON web_honeypot_audit_logs(occurred);
CREATE TABLE IF NOT EXISTS web_honeypot_notification_jobs (
  id INTEGER PRIMARY KEY, kind TEXT NOT NULL, ip TEXT NOT NULL, rule TEXT NOT NULL, path TEXT NOT NULL,
  score INTEGER NOT NULL, expires INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
  due INTEGER NOT NULL, scope TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS web_honeypot_notification_due ON web_honeypot_notification_jobs(due);
