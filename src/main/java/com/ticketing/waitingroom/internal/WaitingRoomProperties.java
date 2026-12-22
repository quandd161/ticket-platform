package com.ticketing.waitingroom.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param tick        chu kỳ cho người vào
 * @param refresh     chu kỳ đọc lại cấu hình phòng chờ: instance khác bật/tắt phòng thì ở đây thấy trễ tối đa chừng này
 * @param passSecret  khoá ký pass
 */
@ConfigurationProperties("ticketing.waiting-room")
record WaitingRoomProperties(Duration tick, Duration refresh, String passSecret) {
}
