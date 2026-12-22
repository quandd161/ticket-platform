-- Suất diễn có dòng ở đây thì phải qua phòng chờ mới giữ được vé. Hàng đợi nằm ở Redis.
CREATE TABLE waiting_room (
    performance_id    BIGINT      PRIMARY KEY REFERENCES performance (id),
    opens_at          TIMESTAMPTZ NOT NULL,
    admit_per_second  INT         NOT NULL CHECK (admit_per_second > 0),
    max_active        INT         NOT NULL CHECK (max_active > 0),
    pass_ttl_seconds  INT         NOT NULL CHECK (pass_ttl_seconds > 0)
);
