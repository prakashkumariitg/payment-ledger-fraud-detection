package dev.prakash.ledger.intent;

import java.util.Set;

/** Who is calling: a named credential, the user it acts for, and what it may do. */
public record Principal(String name, String ownerId, Set<String> scopes) {
}
