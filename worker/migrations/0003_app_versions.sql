CREATE TABLE IF NOT EXISTS app_versions (
  platform TEXT PRIMARY KEY,
  allowed_version TEXT NOT NULL,
  recent_version TEXT NOT NULL,
  updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);
