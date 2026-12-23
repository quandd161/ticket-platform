package com.ticketing.notification;

/** Nơi khác ngoài kho cũng có vé để bán (chợ bán lại). Người đang chờ vé được báo khi có một nguồn nào đó còn vé. */
public interface TicketSource {

    boolean hasTickets(long performanceId);
}
