package com.dezxxx.provider.service;

import java.time.Instant;
import java.time.OffsetDateTime;

// both list dates are optional; a missing one becomes an open bound, so the query never binds a NULL
// that PostgreSQL cannot type
record CreatedAtRange(Instant from, Instant to) {

    private static final Instant EARLIEST = Instant.EPOCH;
    private static final Instant LATEST = Instant.parse("9999-12-31T23:59:59Z");

    static CreatedAtRange of(OffsetDateTime startDate, OffsetDateTime endDate) {
        return new CreatedAtRange(
                startDate == null ? EARLIEST : startDate.toInstant(),
                endDate == null ? LATEST : endDate.toInstant());
    }
}
