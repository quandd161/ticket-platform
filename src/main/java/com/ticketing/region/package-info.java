/**
 * Chạy ở nhiều vùng (ADR-0024). Mỗi cụm (cell) là một hệ thống đầy đủ có database riêng; mỗi suất diễn thuộc đúng một cụm. Cụm có một vùng chủ nhận
 * mọi lượt ghi, và một bản sao ở vùng khác để đọc tại chỗ và để thay thế. {@code ticketing.region.cell} = 0 (mặc định): không dùng gì ở đây.
 */
@org.springframework.modulith.ApplicationModule(displayName = "Region")
package com.ticketing.region;
