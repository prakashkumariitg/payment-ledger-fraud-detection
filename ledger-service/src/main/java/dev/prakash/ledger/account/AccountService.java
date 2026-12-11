package dev.prakash.ledger.account;

import dev.prakash.ledger.common.Ids;
import dev.prakash.ledger.common.LedgerException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accounts;

    public AccountService(AccountRepository accounts) {
        this.accounts = accounts;
    }

    @Transactional
    public Account create(String ownerName, String currency, AccountType type) {
        if (ownerName == null || ownerName.isBlank() || ownerName.length() > 200) {
            throw LedgerException.validation("owner_name must be 1-200 characters");
        }
        if (!"INR".equals(currency)) {
            throw LedgerException.validation("currency must be INR in v0.1");
        }
        Account account = new Account(Ids.newAccountId(), ownerName, currency, type, "active", null);
        accounts.insert(account);
        return accounts.findById(account.id()).orElseThrow();
    }
}
