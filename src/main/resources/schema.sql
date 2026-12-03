CREATE TABLE IF NOT EXISTS stocks (
    id BIGINT PRIMARY KEY,
    quantity INTEGER NOT NULL CHECK (quantity >= 0)
);

CREATE TABLE IF NOT EXISTS stock_purchase_queues (
    stock_id BIGINT PRIMARY KEY REFERENCES stocks(id),
    last_issued_no BIGINT NOT NULL DEFAULT 0,
    last_processed_no BIGINT NOT NULL DEFAULT 0,
    CHECK (last_processed_no >= 0 AND last_processed_no <= last_issued_no)
);

CREATE TABLE IF NOT EXISTS purchase_requests (
    request_id UUID PRIMARY KEY,
    stock_id BIGINT NOT NULL REFERENCES stock_purchase_queues(stock_id),
    ticket_no BIGINT NOT NULL CHECK (ticket_no > 0),
    buyer_id BIGINT NOT NULL CHECK (buyer_id > 0),
    idempotency_key UUID NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'SUCCESS', 'SOLD_OUT')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    completed_at TIMESTAMPTZ,
    UNIQUE (stock_id, ticket_no),
    UNIQUE (stock_id, buyer_id, idempotency_key),
    CHECK ((status = 'PENDING') = (completed_at IS NULL))
);

-- 대기 중인 접수 행이 outbox를 겸한다. 발행과 소비 사이에 중단돼도 여기에 다시 올 수 있다.
ALTER TABLE purchase_requests ADD COLUMN IF NOT EXISTS next_delivery_at TIMESTAMPTZ NOT NULL DEFAULT '-infinity';
