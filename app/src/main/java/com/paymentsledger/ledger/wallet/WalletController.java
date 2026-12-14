package com.paymentsledger.ledger.wallet;

import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.paymentsledger.ledger.common.ApiException;
import com.paymentsledger.ledger.logging.RequestLog;
import com.paymentsledger.ledger.tenant.ApiKeyAuthFilter;

@RestController
@RequestMapping("/v1/wallets")
public class WalletController {

    private final WalletRepository wallets;

    public WalletController(WalletRepository wallets) {
        this.wallets = wallets;
    }

    @PostMapping
    public ResponseEntity<Wallet> create(@RequestAttribute(ApiKeyAuthFilter.TENANT_ID) long tenantId,
                                         @RequestBody CreateWalletRequest request) {
        RequestLog log = RequestLog.current().operation("CREATE_WALLET");
        String externalRef = request.externalRef();
        if (externalRef == null || externalRef.isBlank() || externalRef.length() > 64) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "externalRef must be 1 to 64 characters");
        }

        Optional<Wallet> created = wallets.insert(tenantId, externalRef);
        if (created.isPresent()) {
            log.walletId(created.get().id());
            return ResponseEntity.status(HttpStatus.CREATED).body(created.get());
        }
        Wallet existing = wallets.findByExternalRef(tenantId, externalRef).orElseThrow();
        log.walletId(existing.id());
        return ResponseEntity.ok(existing);
    }

    @GetMapping("/{walletId}")
    public Wallet get(@RequestAttribute(ApiKeyAuthFilter.TENANT_ID) long tenantId, @PathVariable long walletId) {
        RequestLog.current().operation("GET_WALLET").walletId(walletId);
        return wallets.findById(tenantId, walletId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "WALLET_NOT_FOUND",
                        "Wallet " + walletId + " was not found"));
    }
}