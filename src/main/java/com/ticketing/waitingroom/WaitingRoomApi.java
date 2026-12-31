package com.ticketing.waitingroom;

/** API công khai của module waitingroom. */
public interface WaitingRoomApi {

    /** Suất diễn không còn bán: bỏ phòng chờ, người đang xếp hàng thôi chờ. Idempotent, và không cần biết suất diễn có phòng hay không. */
    void close(long performanceId);
}
