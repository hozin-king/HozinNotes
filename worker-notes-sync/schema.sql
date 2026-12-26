-- Hozin Notes sinkronisasi catatan — tabel di D1 YANG SUDAH ADA (stopwatch-db).
-- Bukan database baru. Jalankan sekali:
--   wrangler d1 execute stopwatch-db --remote --file=schema.sql
-- Server hanya menyimpan ciphertext (teks terenkripsi AES-GCM di perangkat).

CREATE TABLE IF NOT EXISTS notes_sync_accounts (
  account    TEXT PRIMARY KEY,
  token_hash TEXT NOT NULL,
  created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS notes_sync_notes (
  account    TEXT NOT NULL,
  uuid       TEXT NOT NULL,
  cipher     TEXT NOT NULL DEFAULT '',
  iv         TEXT NOT NULL DEFAULT '',
  updated_at INTEGER NOT NULL,
  deleted    INTEGER NOT NULL DEFAULT 0,
  rev        INTEGER NOT NULL DEFAULT 1,
  seq        INTEGER NOT NULL,
  PRIMARY KEY (account, uuid)
);
CREATE INDEX IF NOT EXISTS idx_notes_sync_seq ON notes_sync_notes(account, seq);

CREATE TABLE IF NOT EXISTS notes_sync_counter (
  id  INTEGER PRIMARY KEY CHECK (id = 1),
  seq INTEGER NOT NULL
);
INSERT OR IGNORE INTO notes_sync_counter (id, seq) VALUES (1, 0);
