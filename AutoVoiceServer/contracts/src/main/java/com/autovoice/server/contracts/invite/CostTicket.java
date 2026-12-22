package com.autovoice.server.contracts.invite;

/** One attempt. Late receipts follow the immutable reservation even after disconnect.
 * Missing or ambiguous receipts leave the full amount reserved. */
@FunctionalInterface
public interface CostTicket {
    CostTicket FREE = amount -> {};
    void settle(CostLedger.Amount amount);
}
