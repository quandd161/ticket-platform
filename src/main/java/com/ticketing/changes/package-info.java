/**
 * Changes — huỷ, dời suất diễn và trả vé (ADR-0026). Sở hữu bảng performance_change, refund_window, ticket_return. Module này chỉ điều phối: đơn, tiền, vé,
 * chợ bán lại và kho đều do module sở hữu chúng thay đổi. Không module nào phụ thuộc vào nó.
 */
package com.ticketing.changes;
