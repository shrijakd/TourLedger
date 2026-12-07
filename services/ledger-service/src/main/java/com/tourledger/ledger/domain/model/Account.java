package com.tourledger.ledger.domain.model;

import java.util.Arrays;

/** Chart of accounts. Codes follow the usual ranges: 1xxx assets, 2xxx liabilities, 4xxx income, 5xxx expenses. */
public enum Account {
    CASH("1000", Type.ASSET),
    SUPPLIER_PAYABLE("2000", Type.LIABILITY),
    CUSTOMER_DEPOSITS("2100", Type.LIABILITY),
    REVENUE("4000", Type.INCOME),
    COST_OF_SALES("5000", Type.EXPENSE);

    public enum Type { ASSET, LIABILITY, INCOME, EXPENSE }

    private final String code;
    private final Type type;

    Account(String code, Type type) {
        this.code = code;
        this.type = type;
    }

    public String code() {
        return code;
    }

    public Type type() {
        return type;
    }

    public static Account ofCode(String code) {
        return Arrays.stream(values()).filter(a -> a.code.equals(code)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown account " + code));
    }
}
