package com.autovoice.server.contracts;

/** Validated semantic candidate with its original final ASR text. */
public record NluHit(String text, Intent intent) {}
