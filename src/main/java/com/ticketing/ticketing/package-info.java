/**
 * Ticketing — phát vé QR có chữ ký và soát vé ở cổng. Sở hữu bảng ticket, gate_incident.
 * Vé được phát từ các đơn PAID, xem {@link com.ticketing.order.OrderApi#awaitingTickets}. {@code resale} dùng {@link com.ticketing.ticketing.TicketingApi}
 * để đổi chủ vé.
 */
package com.ticketing.ticketing;
