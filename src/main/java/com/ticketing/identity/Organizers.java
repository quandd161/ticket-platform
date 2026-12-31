package com.ticketing.identity;

import java.util.Optional;

/** Danh sách ban tổ chức. */
public interface Organizers {

    Optional<String> name(long organizerId);
}
