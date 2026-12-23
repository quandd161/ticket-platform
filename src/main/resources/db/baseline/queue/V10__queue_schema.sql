-- Service queue chạy trên DB riêng: các bảng của nó, đúng như sau V10 của monolith (db/migration). Từ V11 hai bên chạy chung các
-- migration ở db/queue (chưa có). DeploymentTests so sánh hai schema.

-- Suất diễn có dòng ở đây thì phải qua phòng chờ mới giữ được vé. Hàng đợi nằm ở Redis.
CREATE TABLE waiting_room (
    performance_id    BIGINT      PRIMARY KEY,
    opens_at          TIMESTAMPTZ NOT NULL,
    admit_per_second  INT         NOT NULL CHECK (admit_per_second > 0),
    max_active        INT         NOT NULL CHECK (max_active > 0),
    pass_ttl_seconds  INT         NOT NULL CHECK (pass_ttl_seconds > 0)
);
