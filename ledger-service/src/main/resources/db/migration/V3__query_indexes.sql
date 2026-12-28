-- ledger schema V3: indexes backing bounded anomaly detection and paginated ledger reads.

CREATE INDEX IF NOT EXISTS idx_ledger_from_recorded ON ledger_entries (from_account, recorded_at DESC);
CREATE INDEX IF NOT EXISTS idx_ledger_recorded_at ON ledger_entries (recorded_at DESC);
