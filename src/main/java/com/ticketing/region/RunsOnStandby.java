package com.ticketing.region;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Job {@code @Scheduled} này chạy cả khi app nối vào bản sao chỉ đọc. Không có annotation này thì job đứng yên ở bản sao: phần lớn job ghi DB, và có job gọi
 * ra ngoài (hoàn tiền, gửi thư) trước khi ghi.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RunsOnStandby {
}
