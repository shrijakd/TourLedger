/**
 * Double-entry model. Pure Java (enforced by HexagonalArchitectureTest).
 * <ul>
 *   <li>{@link com.tourledger.ledger.domain.model.JournalEntry}: an immutable, balanced set of postings;</li>
 *   <li>{@link com.tourledger.ledger.domain.model.LedgerRules}: which accounts each business fact moves;</li>
 *   <li>{@link com.tourledger.ledger.domain.model.Reconciliation}: ledger cash movements vs the PSP's.</li>
 * </ul>
 * The balance invariant is checked here AND by a deferred database trigger (ADR-0015): the domain gives fast,
 * readable errors, the database makes it impossible to bypass.
 */
package com.tourledger.ledger.domain.model;
