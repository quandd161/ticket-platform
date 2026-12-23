package com.ticketing.waitingroom;

import java.util.List;

/** Nơi đọc cấu hình các phòng chờ: DB, hoặc service queue khi cổng chặn nằm ở service khác. */
public interface RoomSource {

    List<Room> all();
}
