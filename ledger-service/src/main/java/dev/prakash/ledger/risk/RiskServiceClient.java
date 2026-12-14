package dev.prakash.ledger.risk;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls POST /v1/score on the risk service (contracts/risk-openapi.yaml). Every way it can go wrong becomes a
 * {@link RiskCallException} with a kind, so the caller can decide what counts against the circuit breaker.
 * No retries: a retry would double the wait exactly when the service is struggling; the caller falls back instead.
 */
public class RiskServiceClient {

    private final HttpClient http;
    private final URI scoreUri;
    private final Duration timeout;
    private final JsonMapper json;

    public RiskServiceClient(String baseUrl, Duration connectTimeout, Duration timeout, JsonMapper json) {
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)        // plain HTTP/1.1: no HTTP/2 upgrade round trip
                .connectTimeout(connectTimeout)
                .build();
        this.scoreUri = URI.create(baseUrl.replaceAll("/$", "") + "/v1/score");
        this.timeout = timeout;
        this.json = json;
    }

    /**
     * One GET /healthz with a generous timeout, at startup. The JVM's first HTTP call pays one-time costs (class
     * loading, JIT, opening the connection) that blew the 50 ms budget in tests: without this, every freshly
     * started ledger would score its first transfers with the rules. Failures are ignored: the service may simply
     * not be up yet, and the breaker handles that.
     */
    public boolean warmUp() {
        HttpRequest request = HttpRequest.newBuilder(scoreUri.resolve("/healthz")).timeout(Duration.ofSeconds(2))
                .GET().build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public RiskDecision score(RiskRequest r) {
        return score(r, Map.of());
    }

    /** @param headers extra request headers, e.g. W3C traceparent so the risk service joins our trace */
    public RiskDecision score(RiskRequest r, Map<String, String> headers) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("transfer_id", r.transferId());
        body.put("source_account_id", r.sourceAccountId());
        body.put("destination_account_id", r.destinationAccountId());
        body.put("amount", r.amount());
        body.put("currency", r.currency());
        body.put("requested_at", r.requestedAt().toString());
        HttpRequest.Builder builder = HttpRequest.newBuilder(scoreUri)
                .timeout(timeout)                            // the whole exchange, after connecting
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        headers.forEach(builder::header);
        HttpRequest request = builder.build();

        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw new RiskCallException(RiskCallException.Kind.UNREACHABLE, e.toString());
        } catch (HttpTimeoutException e) {
            throw new RiskCallException(RiskCallException.Kind.TIMEOUT, "no answer within " + timeout.toMillis() + " ms");
        } catch (IOException e) {
            throw new RiskCallException(RiskCallException.Kind.UNREACHABLE, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RiskCallException(RiskCallException.Kind.UNREACHABLE, "interrupted");
        }

        int status = response.statusCode();
        if (status >= 500) {
            throw new RiskCallException(RiskCallException.Kind.SERVER_ERROR, "HTTP " + status + " " + response.body());
        }
        if (status != 200) {
            throw new RiskCallException(RiskCallException.Kind.REJECTED_OUR_REQUEST, "HTTP " + status + " " + response.body());
        }
        return parse(response.body());
    }

    private RiskDecision parse(String body) {
        try {
            JsonNode n = json.readTree(body);
            String decision = n.required("decision").asString();
            if (!List.of("approve", "hold", "block").contains(decision)) {
                throw new IllegalArgumentException("unknown decision " + decision);
            }
            List<RiskDecision.Reason> reasons = new ArrayList<>();
            for (JsonNode reason : n.required("reasons")) {
                reasons.add(new RiskDecision.Reason(reason.required("code").asString(),
                        reason.required("detail").asString()));
            }
            return new RiskDecision(decision, n.required("score").asDouble(), "model",
                    n.required("model_version").asString(), List.copyOf(reasons));
        } catch (RuntimeException e) {
            throw new RiskCallException(RiskCallException.Kind.BAD_RESPONSE, e.getMessage());
        }
    }
}
