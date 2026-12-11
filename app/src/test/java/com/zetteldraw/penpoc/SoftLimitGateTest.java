package com.zetteldraw.penpoc;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SoftLimitGateTest {
    @Test
    public void tipsOncePerEpochThenSessionCaps() {
        SoftLimitGate gate = new SoftLimitGate();
        assertFalse(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES - 1));
        assertTrue(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES));
        assertFalse(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES + 1_000_000));
        assertFalse(gate.noteCreate("b", SoftLimitGate.ENTER_BYTES));
    }

    @Test
    public void clearBelow12MbRearmsEpochButSessionStillCaps() {
        SoftLimitGate gate = new SoftLimitGate();
        assertTrue(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES));
        assertFalse(gate.noteCreate("a", SoftLimitGate.CLEAR_BYTES - 1));
        assertFalse(gate.noteCreate("a", SoftLimitGate.ENTER_BYTES));
    }

    @Test
    public void freshGateTipsAgainAfterNewProcess() {
        assertTrue(new SoftLimitGate().noteCreate("a", SoftLimitGate.ENTER_BYTES));
        assertTrue(new SoftLimitGate().noteCreate("a", SoftLimitGate.ENTER_BYTES));
    }
}
