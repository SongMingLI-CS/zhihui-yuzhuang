package com.yuzhuang.order.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** A lost checkout response can be recovered without resending the address or creating another order. */
public record GuestOrderRecoveryRequest(
        @NotBlank @Size(max = 128) @Pattern(regexp = "^h5r-[A-Za-z0-9_-]+$") String idempotencyKey,
        @NotBlank @Pattern(regexp = "^[A-Za-z0-9_-]{32}$") String recoveryToken) {
    @Override
    public String toString() {
        return "GuestOrderRecoveryRequest[redacted]";
    }
}
