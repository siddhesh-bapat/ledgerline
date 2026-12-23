package dev.ledgerline.payments.api;

import dev.ledgerline.payments.api.Views.AccountList;
import dev.ledgerline.payments.api.Views.AccountView;
import dev.ledgerline.payments.api.Views.CreateAccountRequest;
import dev.ledgerline.payments.api.Views.FundRequest;
import dev.ledgerline.payments.intake.PaymentIntake;
import dev.ledgerline.payments.store.AccountStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/accounts")
@ConditionalOnBooleanProperty("ledgerline.roles.api")
class AccountController {
    private final AccountStore accounts;
    private final PaymentIntake intake;

    AccountController(AccountStore accounts, PaymentIntake intake) {
        this.accounts = accounts;
        this.intake = intake;
    }

    @PostMapping
    @ApiResponse(responseCode = "201", description = "Account created")
    ResponseEntity<AccountView> create(@Valid @RequestBody CreateAccountRequest request) {
        UUID id = accounts.create(request.label(), request.currency());
        return ResponseEntity.created(URI.create("/accounts/" + id)).body(get(id));
    }

    @GetMapping
    @Operation(summary = "The 100 newest customer accounts")
    AccountList list() {
        return new AccountList(accounts.list(100).stream().map(AccountView::of).toList());
    }

    @GetMapping("/{id}")
    AccountView get(@PathVariable UUID id) {
        return accounts.find(id).map(AccountView::of).orElseThrow(() -> ApiException.notFound("Account"));
    }

    @PostMapping("/{id}/fund")
    @Operation(summary = "Add money from the system funding account")
    @ApiResponse(responseCode = "201", description = "Funded",
            content = @Content(schema = @Schema(implementation = AccountView.class)))
    ResponseEntity<String> fund(@PathVariable UUID id,
                                @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 200) String idempotencyKey,
                                @Valid @RequestBody FundRequest request,
                                @Parameter(hidden = true) @RequestAttribute(AuthFilter.CLIENT_ID) String clientId) {
        return Responses.from(intake.fund(clientId, idempotencyKey, id, request));
    }
}
