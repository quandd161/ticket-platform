package com.ticketing.notification.internal;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** User đăng ký nhận tin. PUT và DELETE nên gọi lại bao nhiêu lần cũng được. */
@RestController
@ResponseStatus(HttpStatus.NO_CONTENT)
class ReminderController {

    private final ReminderService reminders;

    ReminderController(ReminderService reminders) {
        this.reminders = reminders;
    }

    @PutMapping("/api/sale-phases/{salePhaseId}/reminder")
    void remind(@PathVariable long salePhaseId, @RequestHeader("X-User-Id") long userId) {
        reminders.remindBeforeOpening(salePhaseId, userId);
    }

    @DeleteMapping("/api/sale-phases/{salePhaseId}/reminder")
    void forget(@PathVariable long salePhaseId, @RequestHeader("X-User-Id") long userId) {
        reminders.cancelReminder(salePhaseId, userId);
    }

    @PutMapping("/api/performances/{performanceId}/restock-watch")
    void watch(@PathVariable long performanceId, @RequestHeader("X-User-Id") long userId) {
        reminders.watchRestock(performanceId, userId);
    }

    @DeleteMapping("/api/performances/{performanceId}/restock-watch")
    void unwatch(@PathVariable long performanceId, @RequestHeader("X-User-Id") long userId) {
        reminders.unwatchRestock(performanceId, userId);
    }
}
