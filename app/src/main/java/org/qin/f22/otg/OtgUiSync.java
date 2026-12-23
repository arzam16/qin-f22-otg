// SPDX-License-Identifier: MIT
package org.qin.f22.otg;

import java.util.ArrayList;
import java.util.List;

/**
 * In-process coordination between {@link OtgTileService} and
 * {@link MainActivity}.
 *
 * Both components run in the same app process. When the Quick Settings tile
 * starts/finishes a toggle, the tile notifies the activity on the main thread
 * so the visible screen can immediately reflect the in-flight (busy/grayed)
 * state and then refresh its status snapshot. A monotonically increasing
 * generation counter lets the activity discard any status snapshot that was
 * captured before the tile action completed, preventing an older snapshot
 * from overwriting newer state.
 *
 * This class is plain Java (no Android dependencies) so it can be unit-tested
 * on the host. Calls that dispatch to listeners must happen on the main
 * thread.
 */
final class OtgUiSync {
    interface Listener {
        void onTileToggleStarted(Boolean targetOn, long generation);

        void onTileToggleFinished(Boolean finalState, boolean toggleOk, long generation);
    }

    private static final List<Listener> sListeners = new ArrayList<>();
    private static boolean sTileInFlight;
    private static Boolean sTileTargetOn;
    private static long sGeneration;
    private static Boolean sLastKnownState;

    private OtgUiSync() {
    }

    static synchronized long generation() {
        return sGeneration;
    }

    static synchronized long bumpGeneration() {
        return ++sGeneration;
    }

    static synchronized boolean isTileInFlight() {
        return sTileInFlight;
    }

    static synchronized Boolean tileTargetOn() {
        return sTileTargetOn;
    }

    /** Share the last observed OTG state across activity and tile. */
    static synchronized void setLastKnownState(Boolean state) {
        if (state != null) {
            sLastKnownState = state;
        }
    }

    static synchronized Boolean getLastKnownState() {
        return sLastKnownState;
    }

    static synchronized void register(Listener listener) {
        if (listener != null && !sListeners.contains(listener)) {
            sListeners.add(listener);
        }
    }

    static synchronized void unregister(Listener listener) {
        sListeners.remove(listener);
    }

    /**
     * Called on the main thread by the tile right before it queues the root
     * toggle. {@code targetOn}: TRUE = enabling, FALSE = disabling, null =
     * unknown/current state not yet known.
     */
    static void notifyTileToggleStarted(Boolean targetOn) {
        List<Listener> snapshot;
        long gen;
        synchronized (OtgUiSync.class) {
            sTileInFlight = true;
            sTileTargetOn = targetOn;
            gen = ++sGeneration;
            snapshot = new ArrayList<>(sListeners);
        }
        for (Listener l : snapshot) {
            l.onTileToggleStarted(targetOn, gen);
        }
    }

    /** Called on the main thread after the tile's background toggle finished. */
    static void notifyTileToggleFinished(Boolean finalState, boolean toggleOk) {
        List<Listener> snapshot;
        long gen;
        synchronized (OtgUiSync.class) {
            sTileInFlight = false;
            sTileTargetOn = null;
            gen = ++sGeneration;
            snapshot = new ArrayList<>(sListeners);
        }
        for (Listener l : snapshot) {
            l.onTileToggleFinished(finalState, toggleOk, gen);
        }
    }
}
