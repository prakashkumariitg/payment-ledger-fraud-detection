package dev.prakash.ledger.payout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A bank over real HTTP. Keeps the contract (one payment per reference, repeats get the same answer) and misbehaves on cue. */
class FakeBank implements AutoCloseable {

    enum Fault {
        NONE, REFUSE,
        PAYS_BUT_ANSWERS_TOO_LATE, PAYS_BUT_DROPS_THE_CONNECTION,    // paid, and we can't know it
        REFUSES_BUT_ANSWERS_TOO_LATE,
        ERROR_500, ERROR_400, GARBAGE, SILENT                         // not paid, and we can't know it
    }

    final Queue<Fault> script = new ConcurrentLinkedQueue<>();       // one per request; NONE when empty
    final Map<String, String> outcomes = new ConcurrentHashMap<>();  // reference -> paid | refused
    final Map<String, Long> moneySent = new ConcurrentHashMap<>();   // reference -> paise actually sent
    final AtomicInteger requests = new AtomicInteger();
    private final JsonMapper json = new JsonMapper();
    private final HttpServer server;

    FakeBank() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.createContext("/v1/payouts", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void reset() {
        script.clear();
        outcomes.clear();
        moneySent.clear();
        requests.set(0);
    }

    private void handle(HttpExchange x) throws IOException {
        requests.incrementAndGet();
        JsonNode body = json.readTree(x.getRequestBody().readAllBytes());
        Fault fault = script.isEmpty() ? Fault.NONE : script.poll();
        switch (fault) {
            case ERROR_500 -> reply(x, 500, "{}");
            case ERROR_400 -> reply(x, 400, "{\"status\":\"refused\",\"reason\":\"malformed\"}");
            case GARBAGE -> reply(x, 200, "<html>maintenance</html>");
            case SILENT -> sleepThenClose(x);
            default -> {
                String ref = body.get("reference").asString();
                boolean refuse = fault == Fault.REFUSE || fault == Fault.REFUSES_BUT_ANSWERS_TOO_LATE;
                String outcome = outcomes.computeIfAbsent(ref, r -> refuse ? "refused" : "paid");
                if ("paid".equals(outcome)) {
                    moneySent.putIfAbsent(ref, body.get("amount").asLong());   // leaves once per reference
                }
                if (fault == Fault.PAYS_BUT_DROPS_THE_CONNECTION) {
                    x.close();
                } else if (fault == Fault.PAYS_BUT_ANSWERS_TOO_LATE || fault == Fault.REFUSES_BUT_ANSWERS_TOO_LATE) {
                    sleepThenClose(x);
                } else {
                    reply(x, 200, "paid".equals(outcome) ? "{\"status\":\"paid\"}"
                            : "{\"status\":\"refused\",\"reason\":\"account_closed\"}");
                }
            }
        }
    }

    private static void sleepThenClose(HttpExchange x) {
        try {
            Thread.sleep(800);                                       // the client's timeout in tests is 300 ms
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        x.close();
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
