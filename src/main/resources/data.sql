-- 재실행해도 이미 판매된 재고와 발급한 번호를 유지한다.
INSERT INTO stocks (id, quantity) VALUES (1, 2) ON CONFLICT (id) DO NOTHING;
INSERT INTO stock_purchase_queues (stock_id)
SELECT id FROM stocks
ON CONFLICT (stock_id) DO NOTHING;
