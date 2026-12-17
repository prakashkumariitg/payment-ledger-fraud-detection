package dev.prakash.ledger.payout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * POST {bank}/v1/payouts → 200 {"status":"paid"} or {"status":"refused","reason":"..."}. Only those two bodies are
 * answers. Everything else, 4xx included, is "unknown": guessing "refused" could refund money the bank has sent.
 */
@Component
public class HttpBankClient implements BankClient {

    private final HttpClient http;
    private final URI uri;
    private final Duration timeout;
    private final JsonMapper json;

    public HttpBankClient(@Value("${ledger.bank.url}") String baseUrl,
            @Value("${ledger.bank.connect-timeout}") Duration connectTimeout,
            @Value("${ledger.bank.timeout}") Duration timeout, JsonMapper json) {
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout).build();
        this.uri = URI.create(baseUrl.replaceAll("/$", "") + "/v1/payouts");
        this.timeout = timeout;
        this.json = json;
    }

    @Override
    public Answer pay(String reference, String bankAccount, long amount, String currency) {
        String body = json.writeValueAsString(Map.of("reference", reference, "account", bankAccount,
                "amount", amount, "currency", currency));
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new BankOutcomeUnknown(e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BankOutcomeUnknown("interrupted");
        }
        if (response.statusCode() != 200) {
            throw new BankOutcomeUnknown("HTTP " + response.statusCode());
        }
        try {
            JsonNode n = json.readTree(response.body());
            return switch (n.required("status").asString()) {
                case "paid" -> new Answer(true, null);
                case "refused" -> new Answer(false, n.required("reason").asString());
                default -> throw new BankOutcomeUnknown("unexpected status in " + response.body());
            };
        } catch (BankOutcomeUnknown e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BankOutcomeUnknown("unreadable answer: " + e.getMessage());
        }
    }
}
