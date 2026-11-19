package com.zetteldraw.penpoc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SoftLimitGateTest {
    @Test
    public void tipsOncePerEpochThenClearsBelowHysteresis() {
        SoftLimitGate gate = new SoftLimitGate();
        assertFalse(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES - 1));
        assertTrue(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES));
        assertFalse(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES + 1_000_000));
        // Session cap: other notebook also suppressed.
        assertFalse(gate.noteCreate("b", SoftLimitGate.ENTER_BYTES));
    }

    @Test
    public void clearBelow12MbRearmsEpochButSessionStillCaps() {
        SoftLimitGate gate = new SoftLimitGate();
        assertTrue(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES));
        assertFalse(gate.noteCreate("a", SoftLimitGate.CLEAR_BYTES - 1)); // clears epoch, no tip
        // Session already used — still no tip after re-enter.
        assertFalse(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES));
    }

    @Test
    public void freshGateTipsAgainAfterNewProcess() {
        SoftLimitGate first = new SoftLimitGate();
        assertTrue(first.noteCreate("a", SoftLimitGate.ENTER_BYTES));
        SoftLimitGate second = new SoftLimitGate();
        assertTrue(second.noteCreate("a", SoftLimitGate.ENTER_BYTES));
    }
}
