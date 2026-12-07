package com.tourledger.ledger.adapter.out.payments;

import com.tourledger.ledger.application.port.out.SettlementSource;
import com.tourledger.ledger.domain.model.Reconciliation.CashMovement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

/**
 * Reads the report and converts it to signed cash movements (CHARGE +, REFUND −), the ledger's sign convention for
 * account 1000. Short timeouts: this runs from a batch job that can simply be re-run.
 */
@Component
class PaymentServiceSettlementClient implements SettlementSource {

    private final RestClient http;

    PaymentServiceSettlementClient(RestClient.Builder builder,
                                   @Value("${tourledger.ledger.payment-service.base-url}") String baseUrl,
                                   @Value("${tourledger.ledger.payment-service.timeout:5s}") Duration timeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        this.http = builder.baseUrl(baseUrl).requestFactory(factory).build();
    }

    @Override
    public List<CashMovement> settlements(LocalDate businessDate) {
        try {
            Report report = http.get().uri("/api/v1/reports/settlements?date={date}", businessDate)
                    .retrieve().body(Report.class);
            if (report == null || report.lines() == null) {
                throw new SettlementSourceUnavailableException("empty settlement report for " + businessDate, null);
            }
            return report.lines().stream().map(PaymentServiceSettlementClient::movement).toList();
        } catch (RestClientException e) {
            throw new SettlementSourceUnavailableException("settlement report for " + businessDate
                    + " unavailable: " + e.getMessage(), e);
        }
    }

    private static CashMovement movement(Line line) {
        long signed = switch (line.type()) {
            case "CHARGE" -> line.amountMinor();
            case "REFUND" -> -line.amountMinor();
            default -> throw new IllegalArgumentException("unknown settlement line type " + line.type());
        };
        return new CashMovement(line.pspReference(), signed, line.currency());
    }

    record Report(LocalDate date, List<Line> lines) {
    }

    record Line(String type, String pspReference, long amountMinor, String currency) {
    }
}
