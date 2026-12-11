-- Payments Ledger: database schema v1 (PostgreSQL 16+)
-- Money is always stored as BIGINT paise (₹1 = 100 paise). Never decimals.

BEGIN;

-- Tenants: the businesses that use our API (e.g. QuickMart, RideNow)
CREATE TABLE tenants (
    id               BIGSERIAL   PRIMARY KEY,
    slug             TEXT        NOT NULL UNIQUE CHECK (slug ~ '^[a-z0-9-]{2,40}$'),
    name             TEXT        NOT NULL,
    fee_bps          INTEGER     NOT NULL DEFAULT 50  CHECK (fee_bps BETWEEN 0 AND 1000),
    rate_limit_rps   INTEGER     NOT NULL DEFAULT 50  CHECK (rate_limit_rps > 0),
    rate_limit_burst INTEGER     NOT NULL DEFAULT 100 CHECK (rate_limit_burst > 0),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- API keys: each tenant's secret key. We store only a HASH of it, never the key itself.
CREATE TABLE api_keys (
    id          BIGSERIAL   PRIMARY KEY,
    tenant_id   BIGINT      NOT NULL REFERENCES tenants (id),
    key_prefix  TEXT        NOT NULL,
    key_hash    TEXT        NOT NULL UNIQUE,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at  TIMESTAMPTZ
);
CREATE INDEX api_keys_tenant_idx ON api_keys (tenant_id);

-- Accounts: where money sits. Each tenant has ONE settlement account,
-- ONE fee account, and many wallets (one per customer).
CREATE TABLE accounts (
    id            BIGSERIAL   PRIMARY KEY,
    tenant_id     BIGINT      NOT NULL REFERENCES tenants (id),
    kind          TEXT        NOT NULL CHECK (kind IN ('WALLET', 'SETTLEMENT', 'FEE')),
    external_ref  TEXT,
    balance_paise BIGINT      NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT accounts_external_ref_only_for_wallets CHECK ((kind = 'WALLET') = (external_ref IS NOT NULL)),
    CONSTRAINT accounts_no_negative_balance          CHECK (kind = 'SETTLEMENT' OR balance_paise >= 0),
    CONSTRAINT accounts_id_tenant_uniq               UNIQUE (id, tenant_id)
);
CREATE UNIQUE INDEX accounts_one_system_account_per_tenant
    ON accounts (tenant_id, kind) WHERE kind IN ('SETTLEMENT', 'FEE');
CREATE UNIQUE INDEX accounts_wallet_external_ref_uniq
    ON accounts (tenant_id, external_ref) WHERE kind = 'WALLET';

-- Transactions: one row per money movement (a top-up or a transfer).
-- Think of it as the HEADER of a receipt; the entries table holds the lines.
CREATE TABLE transactions (
    id              BIGSERIAL   PRIMARY KEY,
    tenant_id       BIGINT      NOT NULL REFERENCES tenants (id),
    kind            TEXT        NOT NULL CHECK (kind IN ('TOPUP', 'TRANSFER', 'ADJUSTMENT')),
    idempotency_key TEXT        NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 255),
    request_hash    TEXT        NOT NULL,
    amount_paise    BIGINT      NOT NULL CHECK (amount_paise > 0),
    fee_paise       BIGINT      NOT NULL DEFAULT 0 CHECK (fee_paise >= 0),
    app_version     TEXT        NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT transactions_idempotency_uniq UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT transactions_id_tenant_uniq   UNIQUE (id, tenant_id)
);
CREATE INDEX transactions_version_idx ON transactions (app_version, created_at);
CREATE INDEX transactions_tenant_idx  ON transactions (tenant_id, created_at);

-- Entries: the LINES of each transaction. For every transaction, its entries
-- must add up to ZERO. Positive = money in (credit), negative = money out (debit).
CREATE TABLE entries (
    id             BIGSERIAL   PRIMARY KEY,
    tenant_id      BIGINT      NOT NULL,
    transaction_id BIGINT      NOT NULL,
    account_id     BIGINT      NOT NULL,
    amount_paise   BIGINT      NOT NULL CHECK (amount_paise <> 0),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (transaction_id, tenant_id) REFERENCES transactions (id, tenant_id),
    FOREIGN KEY (account_id, tenant_id)     REFERENCES accounts (id, tenant_id)
);
CREATE INDEX entries_transaction_idx ON entries (transaction_id);
CREATE INDEX entries_account_idx     ON entries (account_id, id);

-- Append-only guard: ledger history can never be edited or deleted.
-- Mistakes are fixed by posting a NEW correcting (ADJUSTMENT) transaction.
CREATE FUNCTION ledger_forbid_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'table % is append-only; post an ADJUSTMENT transaction instead', TG_TABLE_NAME;
END;
$$;

CREATE TRIGGER transactions_append_only BEFORE UPDATE OR DELETE ON transactions
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_change();
CREATE TRIGGER entries_append_only BEFORE UPDATE OR DELETE ON entries
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_change();

COMMIT;