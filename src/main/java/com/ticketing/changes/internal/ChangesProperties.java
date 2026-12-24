package com.ticketing.changes.internal;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param cancelUntil         còn huỷ được tới chừng này sau giờ diễn (mưa bão giữa buổi). Phải nhỏ hơn resale.payout-delay
 * @param minNotice           giờ diễn mới phải cách lúc báo ít nhất chừng này
 * @param refundWindow        dời suất diễn thì nhận trả vé trong chừng này, nếu ban tổ chức không nói khác
 * @param returnsCloseBefore  ngừng nhận trả vé trước giờ diễn chừng này, để danh sách vé chết xong trước khi máy quét offline tải về
 * @param settleAfter         thay đổi chỉ được coi là xong sau chừng này: request đọc trạng thái cũ ngay trước đó có thể commit muộn. Phải dài hơn transaction
 *                            dài nhất (30 giây) và cache đợt bán (5 giây)
 * @param interval            chu kỳ job
 * @param recheck             đã hết việc nhưng chưa được coi là xong thì xem lại sau chừng này
 */
@ConfigurationProperties("ticketing.changes")
record ChangesProperties(Duration cancelUntil, Duration minNotice, Duration refundWindow, Duration returnsCloseBefore, Duration settleAfter,
        Duration interval, Duration recheck, int batchSize) {
}
