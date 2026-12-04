package com.termux.terminal;

import org.junit.Test;

import java.lang.ref.Reference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class TerminalResourceBudgetTest {
    @Test
    public void transitReservationsIncludeBothBuffersDuringGrowth() {
        TerminalGraphicsBudget budget = new TerminalGraphicsBudget(20, 12, 8);
        Object firstOwner = new Object();
        assertTrue(budget.reserveTemporary(5));
        TerminalGraphicsBudget.Charge first = budget.track(firstOwner, 5);

        assertFalse(budget.reserveTemporary(8));
        assertTrue(budget.reserveTemporary(7));
        Object replacementOwner = new Object();
        TerminalGraphicsBudget.Charge replacement = budget.track(replacementOwner, 7);
        budget.release(first);

        assertTrue(budget.reserveTemporary(5));
        budget.releaseReservation(5);
        budget.release(replacement);
        assertTrue(budget.reserveTemporary(12));
        Reference.reachabilityFence(firstOwner);
        Reference.reachabilityFence(replacementOwner);
    }

    @Test
    public void retainedQuotaSpansIndependentOwnersAndReleasesRetiredImages() {
        TerminalGraphicsBudget budget = new TerminalGraphicsBudget(12, 16, 8);
        Object firstOwner = new Object();
        Object secondOwner = new Object();
        assertTrue(budget.reserveTemporary(8));
        TerminalGraphicsBudget.Charge first = budget.track(firstOwner, 8);
        assertTrue(budget.retain(first));

        assertTrue(budget.reserveTemporary(8));
        TerminalGraphicsBudget.Charge second = budget.track(secondOwner, 8);
        assertFalse(budget.retain(second));

        // Simulate collection explicitly so the test does not depend on GC timing.
        assertTrue(first.enqueue());
        assertTrue(budget.retain(second));
        Reference.reachabilityFence(firstOwner);
        Reference.reachabilityFence(secondOwner);
    }

    @Test
    public void retainedImageCountAlsoLimitsSmallAllocations() {
        TerminalGraphicsBudget budget = new TerminalGraphicsBudget(16, 16, 1);
        Object firstOwner = new Object();
        Object secondOwner = new Object();
        assertTrue(budget.reserveTemporary(1));
        TerminalGraphicsBudget.Charge first = budget.track(firstOwner, 1);
        assertTrue(budget.retain(first));

        assertTrue(budget.reserveTemporary(1));
        TerminalGraphicsBudget.Charge second = budget.track(secondOwner, 1);
        assertFalse(budget.retain(second));

        assertTrue(first.enqueue());
        assertTrue(budget.retain(second));
        Reference.reachabilityFence(firstOwner);
        Reference.reachabilityFence(secondOwner);
    }

    @Test
    public void largeGeometryFitsVisibleScreensAndLimitsHistory() {
        int columns = TerminalEmulator.MAX_COLUMNS;
        int rows = TerminalEmulator.maximumRows(columns);
        TerminalEmulator terminal = new TerminalEmulator(new TerminalTestCase.MockTerminalOutput(),
            columns, rows, 8, 12, TerminalEmulator.TERMINAL_TRANSCRIPT_ROWS_MAX, null);

        assertTrue(terminal.getScreen().mTotalRows >= rows);
        assertTrue((long) columns * terminal.getScreen().mTotalRows <= TerminalEmulator.MAIN_BUFFER_CELL_BUDGET);
        assertTrue((long) columns * terminal.mAltBuffer.mTotalRows <= TerminalEmulator.VISIBLE_CELL_BUDGET);
        assertThrows(IllegalArgumentException.class, () -> terminal.resize(columns, rows + 1, 8, 12));

        int smallWidth = 4;
        terminal.resize(smallWidth, rows, 8, 12);
        assertEquals(16_384, terminal.getScreen().mTotalRows);
        assertEquals(rows, terminal.mAltBuffer.mTotalRows);
    }
}
