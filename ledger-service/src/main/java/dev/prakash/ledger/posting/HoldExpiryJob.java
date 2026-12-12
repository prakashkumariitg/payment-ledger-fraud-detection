package dev.prakash.ledger.posting;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Every minute, marks overdue holds as expired. Balances are already correct without it (lazy expiry). */
@Component
class HoldExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(HoldExpiryJob.class);

    private final PostingService posting;

    HoldExpiryJob(PostingService posting) {
        this.posting = posting;
    }

    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "PT1M")
    void expire() {
        int expired = posting.expireDueHolds();
        if (expired > 0) {
            log.info("Expired {} overdue holds", expired);
        }
    }
}
