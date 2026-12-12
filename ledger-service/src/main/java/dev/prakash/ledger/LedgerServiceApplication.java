package dev.prakash.ledger;

import java.util.TimeZone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class LedgerServiceApplication {

	public static void main(String[] args) {
		// Servers run in UTC so stored timestamps never depend on the machine's local time zone.
		TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
		SpringApplication.run(LedgerServiceApplication.class, args);
	}

}
