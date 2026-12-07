package com.tourledger.kernel.money;

import java.util.Currency;

/**
 * Thrown when arithmetic mixes currencies. FX conversion is an explicit business operation
 * (with a rate, a source and a timestamp) and must never happen implicitly inside {@link Money}.
 */
public class CurrencyMismatchException extends IllegalArgumentException {

    public CurrencyMismatchException(Currency left, Currency right) {
        super("Cannot combine %s with %s without an explicit FX conversion".formatted(left, right));
    }
}
