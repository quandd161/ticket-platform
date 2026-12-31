package com.ticketing.identity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * API quản lý mà ban tổ chức (và máy quét của họ) cũng gọi được, chỉ với thứ của mình (ADR-0031). API không có dấu này thì chỉ admin gọi được.
 * <p>
 * Id nằm ở {@code {eventId}}, {@code {performanceId}} hay {@code {priceZoneId}} trên đường dẫn thì đã được kiểm tra trước khi vào controller. Id nằm chỗ khác thì phương
 * thức phải nhận một {@link OrganizerScope} và tự hỏi nó. Không có cả hai thì request bị từ chối.
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ForOrganizers {

    /** Thứ dùng chung, không thuộc về ban tổ chức nào (địa điểm): không có gì để kiểm tra. */
    boolean shared() default false;
}
