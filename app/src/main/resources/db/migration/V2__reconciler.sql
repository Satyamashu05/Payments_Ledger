-- Reconciler: the ledger checks its own books continuously.

-- A correcting (ADJUSTMENT) transaction points at the transaction it repairs. The books are
-- balanced when each original transaction PLUS its corrections sums to zero, because history is
-- append-only: a broken transaction can never be edited, only offset by a new one.
ALTER TABLE transactions
    ADD COLUMN corrects_transaction_id BIGINT REFERENCES transactions (id);
CREATE INDEX transactions_corrects_idx ON transactions (corrects_transaction_id)
    WHERE corrects_transaction_id IS NOT NULL;

-- Every broken rule the reconciler finds, with the app version that wrote the bad data.
-- The release gate asks "any open violations from version X?" right after deploying X.
CREATE TABLE violations (
    id             BIGSERIAL   PRIMARY KEY,
    kind           TEXT        NOT NULL CHECK (kind IN ('UNBALANCED_TRANSACTION', 'NEGATIVE_BALANCE',
                                                        'BALANCE_MISMATCH', 'DUPLICATE_IDEMPOTENCY_KEY')),
    tenant_id      BIGINT      NOT NULL REFERENCES tenants (id),
    transaction_id BIGINT      REFERENCES transactions (id),
    account_id     BIGINT      REFERENCES accounts (id),
    app_version    TEXT        NOT NULL,
    amount_paise   BIGINT      NOT NULL,  -- how far off: the imbalance, the negative balance or the drift
    detail         TEXT        NOT NULL,
    found_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at    TIMESTAMPTZ
);
-- At most one OPEN violation per rule and subject, however many replicas run the checks.
CREATE UNIQUE INDEX violations_open_uniq
    ON violations (kind, coalesce(transaction_id, 0), coalesce(account_id, 0))
    WHERE resolved_at IS NULL;
CREATE INDEX violations_version_idx ON violations (app_version, found_at);
