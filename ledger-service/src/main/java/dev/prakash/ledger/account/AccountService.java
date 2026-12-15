package dev.prakash.ledger.account;

import java.util.Map;

import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;
import dev.prakash.ledger.common.Metadata;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accounts;

    public AccountService(AccountRepository accounts) {
        this.accounts = accounts;
    }

    public Account create(String ownerName, String currency, AccountType type) {
        return create(ownerName, currency, type, Map.of());
    }

    @Transactional
    public Account create(String ownerName, String currency, AccountType type, Map<String, String> metadata,
            String ownerId) {
        Account account = create(ownerName, currency, type, metadata);
        if (ownerId != null) {
            accounts.setOwner(account.id(), ownerId);
        }
        return account;
    }

    @Transactional
    public Account create(String ownerName, String currency, AccountType type, Map<String, String> metadata) {
        if (ownerName == null || ownerName.isBlank() || ownerName.length() > 200) {
            throw LedgerException.validation("owner_name must be 1-200 characters");
        }
        if (!"INR".equals(currency)) {
            throw LedgerException.validation("currency must be INR in v0.1");
        }
        Metadata.validate(metadata);
        Account account = new Account(Ids.newAccountId(), ownerName, currency, type, "active",
                metadata == null ? Map.of() : metadata, null);
        accounts.insert(account);
        return accounts.findById(account.id()).orElseThrow();
    }

    @Transactional(readOnly = true)
    public Account get(String id) {
        return accounts.findById(id).orElseThrow(() -> LedgerException.notFound("account", id));
    }
}
