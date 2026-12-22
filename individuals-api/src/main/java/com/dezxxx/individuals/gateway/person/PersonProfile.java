package com.dezxxx.individuals.gateway.person;

import java.time.OffsetDateTime;

public record PersonProfile(String email, String firstName, String lastName, OffsetDateTime registeredAt) {
}
