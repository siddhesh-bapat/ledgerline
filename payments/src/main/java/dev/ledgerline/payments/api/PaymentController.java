package dev.ledgerline.payments.api;

import dev.ledgerline.payments.api.Views.PaymentHistory;
import dev.ledgerline.payments.api.Views.PaymentPage;
import dev.ledgerline.payments.api.Views.PaymentRequest;
import dev.ledgerline.payments.api.Views.PaymentView;
import dev.ledgerline.payments.domain.PaymentState;
import dev.ledgerline.payments.intake.PaymentIntake;
import dev.ledgerline.payments.store.PaymentStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/payments")
@ConditionalOnBooleanProperty("ledgerline.roles.api")
class PaymentController {
    private final PaymentIntake intake;
    private final PaymentStore payments;

    PaymentController(PaymentIntake intake, PaymentStore payments) {
        this.intake = intake;
        this.payments = payments;
    }

    @PostMapping
    @Operation(summary = "Accept a payment for processing",
            description = "Reserves the funds and returns at once. Poll GET /payments/{id} for the outcome. Repeating a "
                    + "request with the same key returns the original response and an Idempotent-Replay header.")
    @ApiResponse(responseCode = "202", description = "Accepted",
            content = @Content(schema = @Schema(implementation = PaymentView.class)))
    @ApiResponse(responseCode = "409", description = "Key already used for a different request", content = @Content)
    @ApiResponse(responseCode = "422", description = "Unknown account, same account, or not enough funds", content = @Content)
    ResponseEntity<String> create(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 200) String idempotencyKey,
                                  @Valid @RequestBody PaymentRequest request,
                                  @Parameter(hidden = true) @RequestAttribute(AuthFilter.CLIENT_ID) String clientId) {
        return Responses.from(intake.accept(clientId, idempotencyKey, request));
    }

    @GetMapping("/{id}")
    PaymentView get(@PathVariable UUID id) {
        return payments.find(id).map(PaymentView::of).orElseThrow(() -> ApiException.notFound("Payment"));
    }

    @GetMapping("/{id}/history")
    PaymentHistory history(@PathVariable UUID id) {
        get(id);
        return new PaymentHistory(id, payments.history(id));
    }

    @GetMapping
    @Operation(summary = "List payments, newest first")
    PaymentPage list(@RequestParam(required = false) PaymentState state,
                     @RequestParam(required = false) UUID before,
                     @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit) {
        List<PaymentView> page = payments.list(state, before, limit).stream().map(PaymentView::of).toList();
        return new PaymentPage(page, page.size() == limit ? page.getLast().id() : null);
    }
}
