/**
 * Virtual Waiting Room — xếp hàng trước khi mua, cho vào theo tốc độ định trước. Đứng trước các module khác như một cái cổng;
 * chỉ {@code changes} gọi nó, để đóng phòng của suất đã huỷ. Sở hữu bảng waiting_room và các key {@code wr:*} ở Redis.
 */
package com.ticketing.waitingroom;
