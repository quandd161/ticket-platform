/**
 * Ticketing — phát vé QR có chữ ký và soát vé ở cổng. Sở hữu bảng ticket, gate_incident.
 * Không module nào khác gọi vào đây: vé được phát từ các đơn PAID, xem {@link com.ticketing.order.OrderApi#awaitingTickets}.
 */
package com.ticketing.ticketing;
