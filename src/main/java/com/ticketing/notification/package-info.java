/**
 * Notification — gửi email: xác nhận vé, hoàn tiền, nhắc giờ mở bán, báo có vé trả lại hoặc bán lại. Sở hữu bảng notification, restock_watch.
 * Module khác chỉ dùng {@link com.ticketing.notification.Notifications}, và cài đặt
 * {@link com.ticketing.notification.TicketSource} nếu cũng có vé để bán. {@code mockmail} giả lập nhà cung cấp email bên ngoài.
 */
package com.ticketing.notification;
