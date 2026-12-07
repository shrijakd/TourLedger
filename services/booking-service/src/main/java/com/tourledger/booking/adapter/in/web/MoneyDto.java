package com.tourledger.booking.adapter.in.web;

import com.tourledger.kernel.money.Money;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * Money on the wire: a decimal STRING plus an ISO-4217 code. Never a JSON number: JavaScript and many JSON libraries
 * parse numbers as binary floating point, and 0.1 + 0.2 != 0.3 is not acceptable in a payments system.
 */
@Schema(example = "{\"amount\": \"129.90\", \"currency\": \"EUR\"}")
record MoneyDto(@NotBlank @Pattern(regexp = "-?\\d{1,15}(\\.\\d{1,4})?") String amount,
                @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency) {

    static MoneyDto from(Money m) {
        return new MoneyDto(m.toDecimal().toPlainString(), m.currencyCode());
    }

    Money toMoney() {
        return Money.of(amount, currency);
    }
}
