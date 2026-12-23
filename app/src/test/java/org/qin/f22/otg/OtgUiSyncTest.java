// SPDX-License-Identifier: MIT
package org.qin.f22.otg;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class OtgUiSyncTest {
    @Test
    public void coordinatesTileAndActivityState() {
        final int[] started = {0, 0};
        final int[] finished = {0, 0};
        final Boolean[] target = {null};
        final Boolean[] finalState = {null};
        final long[] gens = {0, 0};
        OtgUiSync.Listener listener = new OtgUiSync.Listener() {
            @Override
            public void onTileToggleStarted(Boolean targetOn, long generation) {
                started[0]++;
                target[0] = targetOn;
                gens[0] = generation;
            }

            @Override
            public void onTileToggleFinished(Boolean state, boolean ok, long generation) {
                finished[0]++;
                finished[1] = ok ? 1 : 0;
                finalState[0] = state;
                gens[1] = generation;
            }
        };
        OtgUiSync.register(listener);
        OtgUiSync.register(listener); // duplicate registration is ignored
        long g0 = OtgUiSync.generation();
        assertFalse("initial not in flight", OtgUiSync.isTileInFlight());

        OtgUiSync.notifyTileToggleStarted(Boolean.TRUE);
        assertTrue("started dispatched once", started[0] == 1);
        assertEquals("started target", Boolean.TRUE, target[0]);
        assertTrue("in flight after start", OtgUiSync.isTileInFlight());
        assertEquals("inflight target", Boolean.TRUE, OtgUiSync.tileTargetOn());
        assertTrue("start bumps generation", gens[0] > g0);
        long g1 = OtgUiSync.generation();

        OtgUiSync.notifyTileToggleFinished(Boolean.TRUE, true);
        assertTrue("finished dispatched once", finished[0] == 1);
        assertEquals("finished state", Boolean.TRUE, finalState[0]);
        assertEquals("finished ok", Integer.valueOf(1), Integer.valueOf(finished[1]));
        assertTrue("finish bumps generation", gens[1] > g1);
        assertFalse("not in flight after finish", OtgUiSync.isTileInFlight());
        assertNull("no target after finish", OtgUiSync.tileTargetOn());

        // Unknown direction and failure are preserved.
        OtgUiSync.notifyTileToggleStarted(null);
        assertNull("unknown start target", target[0]);
        OtgUiSync.notifyTileToggleFinished(Boolean.FALSE, false);
        assertEquals("failure state", Boolean.FALSE, finalState[0]);
        assertEquals("failure ok", Integer.valueOf(0), Integer.valueOf(finished[1]));

        OtgUiSync.setLastKnownState(Boolean.TRUE);
        assertEquals("shared last known state", Boolean.TRUE, OtgUiSync.getLastKnownState());
        OtgUiSync.setLastKnownState(null);
        assertEquals("null does not clear shared state", Boolean.TRUE, OtgUiSync.getLastKnownState());

        long g2 = OtgUiSync.generation();
        long bumped = OtgUiSync.bumpGeneration();
        assertTrue("bumpGeneration advances", bumped > g2);

        OtgUiSync.unregister(listener);
        OtgUiSync.notifyTileToggleStarted(Boolean.FALSE);
        OtgUiSync.notifyTileToggleFinished(Boolean.TRUE, true);
        assertEquals("unregister stops callbacks", Integer.valueOf(2), Integer.valueOf(started[0]));
        assertEquals("unregister stops finish", Integer.valueOf(2), Integer.valueOf(finished[0]));
    }
}
