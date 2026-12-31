package com.ticketing.identity;

import java.util.function.Supplier;

import org.springframework.http.HttpStatus;

import com.ticketing.identity.OrganizerLookup.Kind;
import com.ticketing.shared.BusinessException;

/** Người đang gọi được đụng tới sự kiện nào. Controller nhận nó làm tham số, xem {@link ForOrganizers}. */
public final class OrganizerScope {

    /** Admin: mọi sự kiện, kể cả sự kiện chưa giao cho ai. */
    public static final OrganizerScope EVERYTHING = new OrganizerScope(null, null);

    private final Long organizerId;
    private final Supplier<OrganizerLookup> lookup;

    private OrganizerScope(Long organizerId, Supplier<OrganizerLookup> lookup) {
        this.organizerId = organizerId;
        this.lookup = lookup;
    }

    public static OrganizerScope of(long organizerId, Supplier<OrganizerLookup> lookup) {
        return new OrganizerScope(organizerId, lookup);
    }

    /** @return null nếu không bị giới hạn */
    public Long organizerId() {
        return organizerId;
    }

    public boolean limited() {
        return organizerId != null;
    }

    public boolean covers(Kind kind, long id) {
        return !limited() || lookup.get().organizerOf(kind, id).filter(organizerId::equals).isPresent();
    }

    /** Không có thứ này thì cũng trả lời như vậy: không phải của mình. */
    public void require(Kind kind, long id) {
        if (!covers(kind, id)) {
            throw notYours();
        }
    }

    public static BusinessException notYours() {
        return new BusinessException(HttpStatus.FORBIDDEN, "not-your-event", "This belongs to another organizer");
    }
}
