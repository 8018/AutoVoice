package com.autovoice.server.agentloop;

import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContinuationBudgetTest {
    @Test void deadlineConsumedInQueue() {
        assertTrue(ContinuationBudget.canContinue(5, OptionalLong.of(4), 3));
        assertFalse(ContinuationBudget.canContinue(5, OptionalLong.of(3), 3));
        assertFalse(ContinuationBudget.canContinue(3, OptionalLong.of(5), 3));
        assertFalse(ContinuationBudget.canContinue(5, OptionalLong.empty(), 3));
        assertFalse(ContinuationBudget.canContinue(5, OptionalLong.of(5), -1));
    }

    @Test void reserveWholeBatchReleaseUnusedAndNeverExceedFour() {
        var budget = new ContinuationBudget();
        assertFalse(budget.tryBatch(0));
        assertFalse(budget.tryBatch(3));
        assertTrue(budget.tryBatch(2));
        assertFalse(budget.tryBatch(1));
        assertTrue(budget.dispatch());
        budget.releaseUnused();
        assertTrue(budget.tryBatch(2));
        assertTrue(budget.dispatch());
        assertTrue(budget.dispatch());
        assertFalse(budget.dispatch());
        assertFalse(budget.tryBatch(2));
        assertTrue(budget.tryBatch(1));
        assertTrue(budget.dispatch());
        assertFalse(budget.tryBatch(1));
        assertFalse(budget.hasCapacity());
    }

    @Test void correctionAndRetryAreIndependentAndSingleUse() {
        var budget = new ContinuationBudget();
        assertTrue(budget.tryCorrection());
        assertFalse(budget.tryCorrection());
        assertTrue(budget.tryRetry());
        assertFalse(budget.tryRetry());
    }
}
