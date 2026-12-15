package dev.prakash.ledger.intent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

import dev.prakash.ledger.common.LedgerException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Static bearer tokens for local development: {@code name=token|usr_owner|scope,scope;...} in ledger.auth.tokens.
 * Each token acts for one user and carries scopes. The agent's token has intents:create but never intents:confirm,
 * so whatever a prompt persuades the model to try, a confirm from the agent is answered 403.
 *
 * <p>Only the SHA-256 of each token is kept; a presented token is hashed and looked up, so the lookup's timing
 * depends on the hash, not on how many leading characters of a real token were guessed. Production would use
 * signed, expiring tokens from an identity provider; the scope checks stay the same.
 */
@Component
public class TokenAuth {

    private final Map<String, Principal> byHash = new HashMap<>();

    public TokenAuth(@Value("${ledger.auth.tokens:}") String config) {
        for (String entry : config.split(";")) {
            if (entry.isBlank()) {
                continue;
            }
            String[] nameRest = entry.trim().split("=", 2);
            String[] parts = nameRest[1].split("\\|");
            if (parts.length != 3 || !parts[1].matches("^usr_[a-z0-9_]{1,40}$")) {
                throw new IllegalArgumentException("ledger.auth.tokens entry must be name=token|usr_owner|scopes");
            }
            byHash.put(sha256(parts[0]), new Principal(nameRest[0], parts[1], Set.of(parts[2].split(","))));
        }
    }

    /** 401 if the token is missing or unknown, 403 if it lacks the scope. */
    public Principal require(String authorization, String scope) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new LedgerException("unauthorized", "a bearer token is required");
        }
        Principal p = byHash.get(sha256(authorization.substring("Bearer ".length()).trim()));
        if (p == null) {
            throw new LedgerException("unauthorized", "unknown or invalid token");
        }
        if (!p.scopes().contains(scope)) {
            throw new LedgerException("insufficient_scope", scope + " is required");
        }
        return p;
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
