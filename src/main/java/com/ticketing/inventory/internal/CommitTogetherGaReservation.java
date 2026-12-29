package com.ticketing.inventory.internal;

import java.sql.SQLException;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * v2b+precheck, thêm một điểm: UPDATE kho và COMMIT tới Postgres trong cùng một lượt gửi. Ở v2b, Postgres khoá dòng kho rồi ngồi chờ app gửi
 * COMMIT; app treo hay chậm đúng lúc đó thì mọi người khác đứng chờ theo. Ở đây khoá chỉ sống bên trong Postgres.
 * <p>
 * Không được hỏi lại app giữa chừng, nên câu trừ kho phải tự làm hỏng transaction khi thiếu vé: trừ thẳng và để ràng buộc
 * {@code available >= 0} chặn. Postgres bỏ qua mọi lệnh sau câu lỗi, kể cả COMMIT.
 */
@Component
class CommitTogetherGaReservation implements GaReservationStrategy {

    private static final String CHECK_VIOLATION = "23514";

    private final LockLatePrecheckGaReservation lockLate;
    private final JdbcClient jdbc;

    CommitTogetherGaReservation(LockLatePrecheckGaReservation lockLate, JdbcClient jdbc) {
        this.lockLate = lockLate;
        this.jdbc = jdbc;
    }

    @Override
    public InventoryProperties.GaStrategy kind() {
        return InventoryProperties.GaStrategy.V2B_COMMIT_TOGETHER;
    }

    @Override
    public boolean lockLate() {
        return true;
    }

    @Override
    public boolean commitsWithStock() {
        return true;
    }

    @Override
    public boolean definitelySoldOut(long gaInventoryId, int quantity) {
        return lockLate.definitelySoldOut(gaInventoryId, quantity);
    }

    /** Dùng khi transaction là của bên gọi khác, không được COMMIT thay họ. */
    @Override
    public boolean reserve(long gaInventoryId, int quantity) {
        return lockLate.reserve(gaInventoryId, quantity);
    }

    @Override
    public boolean reserveAndCommit(long gaInventoryId, int quantity) {
        int updated;
        try {
            updated = jdbc.sql("UPDATE ga_inventory SET available = available - ?, version = version + 1 WHERE id = ?" + InventoryRepository.THEN_COMMIT)
                    .params(quantity, gaInventoryId)
                    .update();
        } catch (DataIntegrityViolationException e) {
            if (e.getMostSpecificCause() instanceof SQLException sql && CHECK_VIOLATION.equals(sql.getSQLState())) {
                return false;
            }
            throw e;
        }
        if (updated != 1) { // dòng kho không bao giờ bị xoá, và HoldService đã kiểm tra id
            throw new IllegalStateException("Hold committed without stock: ga_inventory " + gaInventoryId + " does not exist");
        }
        return true;
    }
}
