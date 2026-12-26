package com.autovoice.server.contracts;

/** One attempt. Late receipts follow the immutable reservation even after disconnect.
 * Missing or ambiguous receipts leave the full amount reserved. */
@FunctionalInterface
public interface AttemptTicket {
    AttemptTicket FREE = amount -> {};
    /** Opaque to the dialogue engine. Metering adapters own the concrete reservation and receipt. */
    interface Reservation {}
    interface Receipt {}
    void settle(Receipt amount);
}
