-- P2 v2c: chia kho vé đứng thành nhiều dòng (bucket) để nhiều transaction trừ kho song song.
-- Vé còn lại của một ga_inventory = ga_inventory.available + sum(ga_inventory_bucket.available).
-- Kho tạo ra khi chiến lược là V2C_BUCKETED: toàn bộ vé nằm ở bucket, ga_inventory.available = 0.
-- Kho không bucket: bảng này không có dòng nào, mọi thứ như trước.
CREATE TABLE ga_inventory_bucket (
    ga_inventory_id  BIGINT   NOT NULL REFERENCES ga_inventory (id),
    bucket_no        SMALLINT NOT NULL CHECK (bucket_no >= 0),
    available        INT      NOT NULL CHECK (available >= 0),
    PRIMARY KEY (ga_inventory_id, bucket_no)
);

-- Bucket đã trừ cho hold_item này, để trả kho về đúng chỗ. NULL = trừ ở dòng ga_inventory.
ALTER TABLE hold_item ADD COLUMN bucket_no SMALLINT;
