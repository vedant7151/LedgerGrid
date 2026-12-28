-- ledger schema V2: enforce NOT NULL on hash-chain columns so every ledger entry
-- must be validly linked into the chain at write time.

ALTER TABLE ledger_entries
    ALTER COLUMN chain_index SET NOT NULL,
    ALTER COLUMN previous_hash SET NOT NULL,
    ALTER COLUMN entry_hash SET NOT NULL;
