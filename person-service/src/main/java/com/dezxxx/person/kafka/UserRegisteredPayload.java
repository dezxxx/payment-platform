package com.dezxxx.person.kafka;

import java.time.Instant;
import java.util.UUID;

public record UserRegisteredPayload(UUID userUid, String email, Instant occurredAt) {
}
