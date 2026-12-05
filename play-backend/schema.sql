-- Cloudflare D1 schema for the SmartManager Play accounts (create with: wrangler d1 execute <db> --file=schema.sql, or paste into the D1 console).
CREATE TABLE IF NOT EXISTS accounts (
  id             TEXT PRIMARY KEY,
  email          TEXT NOT NULL UNIQUE,
  email_verified INTEGER NOT NULL DEFAULT 0,
  pw_hash        TEXT,
  pw_salt        TEXT,
  pw_iter        INTEGER,
  google_sub     TEXT UNIQUE,
  created_at     INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS sessions (
  token_hash TEXT PRIMARY KEY,
  account_id TEXT NOT NULL,
  device_id  TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  last_used  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS sessions_account ON sessions (account_id);
CREATE TABLE IF NOT EXISTS codes (
  account_id TEXT NOT NULL,
  kind       TEXT NOT NULL,
  code_hash  TEXT NOT NULL,
  expires_at INTEGER NOT NULL,
  attempts   INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (account_id, kind)
);
CREATE TABLE IF NOT EXISTS login_failures (
  email        TEXT PRIMARY KEY,
  count        INTEGER NOT NULL,
  locked_until INTEGER NOT NULL DEFAULT 0,
  updated_at   INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS purchases (
  token_hash TEXT PRIMARY KEY,
  token      TEXT NOT NULL,
  account_id TEXT NOT NULL,
  product_id TEXT NOT NULL,
  linked_at  INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS purchases_account ON purchases (account_id);
