-- Nhiều vùng (ADR-0024): cổng thanh toán giả lập nằm ngoài cả hai vùng, nên mỗi giao dịch phải nói kết quả gửi về đâu. NULL = chính app này.
ALTER TABLE mock_gateway_payment ADD COLUMN notify_url TEXT;
