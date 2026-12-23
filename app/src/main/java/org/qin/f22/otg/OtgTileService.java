// SPDX-License-Identifier: MIT
package org.qin.f22.otg;

import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/**
 * Quick Settings tile that controls Qin F22 USB OTG host mode through the
 * Magisk module CLI (/system/bin/qin-otg) as root.
 *
 * While the tile is listening (QS panel open), it polls the real state once a
 * second so external changes (e.g. the safety guard disabling OTG on USB
 * unplug) are reflected in the tile even without a rebind.
 */
public class OtgTileService extends TileService {
    private static final String TAG = "QinOtgTile";
    private static final long POLL_INTERVAL_MS = 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean listening = false;
    private boolean refreshInFlight = false;
    /** True while a tile-initiated toggle is running; suppresses duplicates. */
    private boolean toggleInFlight = false;
    /** Last state applied to (or observed for) the tile; null = unknown. */
    private Boolean lastKnownState;

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!listening) {
                return;
            }
            refreshState();
            if (listening) {
                handler.postDelayed(this, POLL_INTERVAL_MS);
            }
        }
    };

    @Override
    public void onTileAdded() {
        super.onTileAdded();
        refreshState();
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        listening = true;
        refreshState();
        handler.removeCallbacks(pollRunnable);
        handler.postDelayed(pollRunnable, POLL_INTERVAL_MS);
    }

    @Override
    public void onStopListening() {
        super.onStopListening();
        listening = false;
        handler.removeCallbacks(pollRunnable);
    }

    @Override
    public void onDestroy() {
        // Only stop this service's polling; keep the persistent shared root
        // shell (OtgRoot) alive across tile rebinds.
        listening = false;
        handler.removeCallbacks(pollRunnable);
        super.onDestroy();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (toggleInFlight) {
            // Do not queue another toggle; report that the click was seen.
            Toast.makeText(this, R.string.tile_busy, Toast.LENGTH_SHORT).show();
            return;
        }
        toggleInFlight = true;

        // Immediate feedback on the main thread while the root toggle runs.
        final Boolean shared = OtgUiSync.getLastKnownState();
        final Boolean known = shared != null ? shared : lastKnownState;
        int waitRes;
        final Boolean targetOn;
        if (Boolean.TRUE.equals(known)) {
            waitRes = R.string.tile_disabling_wait;
            targetOn = Boolean.FALSE;
        } else if (Boolean.FALSE.equals(known)) {
            waitRes = R.string.tile_enabling_wait;
            targetOn = Boolean.TRUE;
        } else {
            waitRes = R.string.tile_updating_wait;
            targetOn = null;
        }
        Toast.makeText(this, waitRes, Toast.LENGTH_SHORT).show();
        OtgUiSync.notifyTileToggleStarted(targetOn);

        OtgRoot.EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                OtgRoot.Result toggleResult = OtgRoot.toggle();
                // Always re-query the real state, even after a refusal/denial.
                Boolean state = OtgRoot.queryState();
                final Boolean finalState = state;
                final boolean toggleOk = toggleResult.ok();
                final String failure;
                if (toggleOk) {
                    failure = null;
                } else {
                    String line = toggleResult.errorLine();
                    if (line.isEmpty()) {
                        line = "root denied? (exit " + toggleResult.exitCode + ")";
                    }
                    failure = line;
                }
                OtgRoot.MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        toggleInFlight = false;
                        applyState(finalState);
                        OtgUiSync.notifyTileToggleFinished(finalState, toggleOk);
                        if (!toggleOk) {
                            String msg = getString(R.string.tile_toggle_failed) + ": " + failure;
                            Toast.makeText(OtgTileService.this, msg, Toast.LENGTH_LONG).show();
                        } else if (finalState != null) {
                            String msg = finalState
                                    ? getString(R.string.tile_state_on)
                                    : getString(R.string.tile_state_off);
                            Toast.makeText(OtgTileService.this, msg, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
    }

    /** Must be called on the main thread. */
    private void refreshState() {
        if (refreshInFlight || toggleInFlight) {
            return;
        }
        refreshInFlight = true;
        OtgRoot.EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                Boolean queried = null;
                try {
                    queried = OtgRoot.queryState();
                } finally {
                    final Boolean state = queried;
                    OtgRoot.MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            refreshInFlight = false;
                            if (!toggleInFlight) {
                                applyState(state);
                            }
                        }
                    });
                }
            }
        });
    }

    /** Must be called on the main thread. */
    private void applyState(Boolean state) {
        if (state != null) {
            OtgUiSync.setLastKnownState(state);
        }
        lastKnownState = state != null ? state : OtgUiSync.getLastKnownState();
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        try {
            tile.setIcon(Icon.createWithResource(this, R.drawable.ic_otg_usb));
            tile.setLabel(getString(R.string.tile_label));
            if (state == null) {
                tile.setState(Tile.STATE_INACTIVE);
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.setStateDescription(getString(R.string.tile_state_unknown));
                }
            } else if (state) {
                tile.setState(Tile.STATE_ACTIVE);
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.setStateDescription(getString(R.string.tile_state_on));
                }
            } else {
                tile.setState(Tile.STATE_INACTIVE);
                if (Build.VERSION.SDK_INT >= 29) {
                    tile.setStateDescription(getString(R.string.tile_state_off));
                }
            }
            tile.updateTile();
        } catch (Exception ignored) {
            // Tile can be torn down between the background query and this post.
        }
    }
}
