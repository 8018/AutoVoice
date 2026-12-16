package com.autovoice.server.skillmanager;

import com.autovoice.server.contracts.EvaluationEvidence;
import com.fasterxml.jackson.databind.JsonNode;

/** Both the evaluator and Studio mask evidence before it crosses their own trust boundary. */
final class StudioEvidence {
    static String mask(String value) { return EvaluationEvidence.mask(value); }
    static JsonNode copy(Object source) { return EvaluationEvidence.copy(source); }
}
