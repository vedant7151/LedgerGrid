-- accounts schema V2: operation-level idempotency so retried debit/credit/refund calls
-- can never apply twice to the same account balance.

CREATE TABLE account_operations (
    id               uuid                        NOT NULL,
    account_id       uuid                        NOT NULL,
    amount           numeric(38,2)               NOT NULL,
    created_at       timestamp(6) with time zone NOT NULL,
    idempotency_key  varchar(255)                NOT NULL,
    operation_type   varchar(16)                 NOT NULL,
    CONSTRAINT account_operations_pkey PRIMARY KEY (id),
    CONSTRAINT uk_account_operations_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT account_operations_type_check CHECK (operation_type IN ('DEBIT', 'CREDIT'))
);
