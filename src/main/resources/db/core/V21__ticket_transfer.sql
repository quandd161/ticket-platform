-- Tặng vé (ADR-0028)

-- ========== ticketing ==========
-- Vé có được nhờ chuyển nhượng: tiền đã trả cho vé nào, và ai trả. Vé mua thì cả hai đều NULL.
-- paid_as có mà gift_from NULL: vé đã tặng rồi được trả lại, người cầm chính là người trả tiền.
ALTER TABLE ticket ADD COLUMN paid_as UUID;
ALTER TABLE ticket ADD COLUMN gift_from BIGINT;
ALTER TABLE ticket ADD CONSTRAINT ticket_gift_not_from_holder CHECK (gift_from IS NULL OR paid_as IS NOT NULL AND gift_from <> user_id);

-- ========== transfer ==========
CREATE TABLE ticket_transfer (
    id              UUID        PRIMARY KEY,
    ticket_id       UUID        NOT NULL,
    performance_id  BIGINT      NOT NULL,
    from_user       BIGINT      NOT NULL,
    to_user         BIGINT      NOT NULL,
    status          TEXT        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'WITHDRAWN')),
    new_ticket_id   UUID        UNIQUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (from_user <> to_user),
    CHECK ((status = 'ACCEPTED') = (new_ticket_id IS NOT NULL))
);
CREATE UNIQUE INDEX transfer_one_offer_per_ticket ON ticket_transfer (ticket_id) WHERE status = 'PENDING';
CREATE INDEX transfer_from_idx ON ticket_transfer (from_user);
CREATE INDEX transfer_to_idx ON ticket_transfer (to_user);
CREATE INDEX transfer_performance_idx ON ticket_transfer (performance_id);
