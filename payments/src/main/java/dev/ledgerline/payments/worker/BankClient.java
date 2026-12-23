package dev.ledgerline.payments.worker;

import dev.ledgerline.payments.config.LedgerlineProperties;
import dev.ledgerline.payments.domain.Payment;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Talks to the bank and turns every possible reply, including silence, into a {@link BankAnswer}. */
@Component
public class BankClient {

    public record Transfer(long seq, String idempotencyKey, UUID reference, String source, String destination,
                           long amountMinor, String currency, String status, String declineReason, int requestCount,
                           Instant createdAt) {
    }

    private record TransferRequest(String source, String destination, long amountMinor, String currency) {
    }

    private record Export(List<Transfer> transfers) {
    }

    private final RestClient http;
    private final MeterRegistry metrics;

    BankClient(RestClient.Builder builder, LedgerlineProperties properties, MeterRegistry metrics) {
        var bank = properties.bank();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(bank.connectTimeout()).build());
        factory.setReadTimeout(bank.readTimeout());
        this.http = builder.requestFactory(factory).baseUrl(bank.url())
                .defaultHeader("Authorization", "Bearer " + bank.apiKey()).build();
        this.metrics = metrics;
    }

    /** Safe to repeat: the payment id is the bank's idempotency key. */
    public BankAnswer submit(Payment p) {
        return counted("submit", ask(p, http.post().uri("/transfers").header("Idempotency-Key", p.id().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TransferRequest(p.sourceAccountId().toString(), p.destinationAccountId().toString(),
                        p.amountMinor(), p.currency())), false));
    }

    public BankAnswer lookup(Payment p) {
        return counted("lookup", ask(p, http.get().uri("/transfers/{key}", p.id()), true));
    }

    /** One page of the bank's transfer list, in the order the bank recorded them. */
    public List<Transfer> export(long after, int limit) {
        return http.get().uri("/transfers?after={after}&limit={limit}", after, limit)
                .retrieve().body(Export.class).transfers();
    }

    private static BankAnswer ask(Payment p, RestClient.RequestHeadersSpec<?> request, boolean isLookup) {
        try {
            return request.exchange((req, response) -> read(p, response, isLookup));
        } catch (RestClientException e) {
            // Includes read timeouts, refused connections and bodies that could not be parsed.
            return new BankAnswer.NoAnswer(e.getCause() == null ? "unreadable response"
                    : e.getCause().getClass().getSimpleName());
        }
    }

    private static BankAnswer read(Payment p, RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response,
                                   boolean isLookup) throws java.io.IOException {
        HttpStatusCode status = ((ClientHttpResponse) response).getStatusCode();
        if (status.is2xxSuccessful()) return interpret(p, response.bodyTo(Transfer.class));
        return switch (status.value()) {
            case 404 -> isLookup ? new BankAnswer.NotFound() : new BankAnswer.NoAnswer("HTTP 404");
            case 400, 409, 422 -> new BankAnswer.Contradiction("Bank refused the request with HTTP " + status.value());
            // Everything else, 5xx included, proves nothing about whether the money moved.
            default -> new BankAnswer.NoAnswer("HTTP " + status.value());
        };
    }

    private static BankAnswer interpret(Payment p, Transfer t) {
        if (t == null || t.status() == null) return new BankAnswer.NoAnswer("empty response");
        if (t.amountMinor() != p.amountMinor() || !p.currency().equals(t.currency())) {
            return new BankAnswer.Contradiction("Bank recorded a different amount");
        }
        return switch (t.status()) {
            case "APPROVED" -> new BankAnswer.Approved(String.valueOf(t.reference()));
            case "DECLINED" -> new BankAnswer.Declined(t.declineReason() == null ? "Declined" : t.declineReason());
            default -> new BankAnswer.NoAnswer("unrecognised status");
        };
    }

    private BankAnswer counted(String call, BankAnswer answer) {
        metrics.counter("ledgerline.bank.calls", "call", call, "answer", answer.getClass().getSimpleName()).increment();
        return answer;
    }
}
