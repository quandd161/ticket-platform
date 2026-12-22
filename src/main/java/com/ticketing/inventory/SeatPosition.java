package com.ticketing.inventory;

/** @param rowNo thứ tự hàng trong khu, 1 = tốt nhất. Hai ghế liền nhau: cùng hàng và {@code number} hơn kém 1 */
public record SeatPosition(long seatId, int rowNo, int number) {
}
