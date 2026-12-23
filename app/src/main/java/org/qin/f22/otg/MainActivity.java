// SPDX-License-Identifier: MIT
package org.qin.f22.otg;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Map;

/**
 * Minimal status screen for the Qin OTG tile app: status rows, one primary
 * toggle button, an expandable Advanced info section, and an "Add Quick
 * Settings tile" action. All root work happens on a background thread; the
 * UI refreshes on resume and after every action.
 */
public class MainActivity extends Activity {
    private static final int COLOR_TEXT = 0xFF212121;
    private static final int COLOR_MUTED = 0xFF616161;
    private static final int COLOR_ACCENT = 0xFF1F6FEB;
    private static final int COLOR_OK = 0xFF1B5E20;
    private static final int COLOR_ERROR = 0xFFB00020;
    private static final int COLOR_WARN = 0xFF8A5300;
    private static final int COLOR_DISABLED_BG = 0xFFE0E0E0;
    private static final int COLOR_DISABLED_TEXT = 0xFF9E9E9E;
    private static final int COLOR_FOCUS_BG = 0xFFE3F2FD;
    private static final int COLOR_ACCENT_FOCUSED = 0xFF1557C0;

    private TextView rootValue;
    private TextView moduleValue;
    private TextView operationValue;
    private TextView stateValue;
    private TextView guardValue;
    private TextView usbValue;
    private TextView powerValue;
    private TextView messageView;
    private Button toggleButton;
    private Button tileButton;
    private Button advancedToggle;
    private TextView advancedView;
    private ScrollView scrollView;
    private boolean advancedExpanded;
    private String lastAdvancedText = "No status data.";
    private String lastNotReadyReason = "";
    /** True only while a local user action (toggle/add tile) is in flight. */
    private boolean localActionBusy;
    /** True while a Quick Settings tile toggle is in flight (shared process). */
    private boolean tileActionBusy;
    /** True while the background status snapshot refresh is running. */
    private boolean refreshing;
    /** A refresh was requested while one was already running; run it next. */
    private boolean refreshPending;
    /** Control that had keypad focus before an update disabled it. */
    private View pendingFocusView;
    /** Last known OTG state, used to pick the in-flight action label. */
    private Boolean currentState;
    /** Last known external-power state: 1 = connected, 0 = none, null = unknown. */
    private Integer externalPower;
    /** True when root + module/analyzer readiness allow enabling host mode. */
    private boolean moduleReady;
    private boolean resumed;
    private static final long POLL_INTERVAL_MS = 1500L;
    private final OtgUiSync.Listener tileSyncListener = new OtgUiSync.Listener() {
        @Override
        public void onTileToggleStarted(Boolean targetOn, long generation) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            setTileActionBusy(true, targetOn);
        }

        @Override
        public void onTileToggleFinished(Boolean finalState, boolean toggleOk, long generation) {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (finalState != null) {
                currentState = finalState;
                // Immediate optimistic row/summary update; the full status
                // query below confirms guard/power/usb/readiness.
                if (finalState) {
                    setValue(stateValue, "On (guard active)", COLOR_OK);
                    setValue(guardValue, "Active", COLOR_OK);
                    setMessage("OTG on — guard active.", COLOR_OK);
                } else {
                    setValue(stateValue, "Off", COLOR_TEXT);
                    setValue(guardValue, "Off", COLOR_TEXT);
                    if (!Integer.valueOf(0).equals(externalPower)) {
                        setMessage("External power connected — unplug before turning OTG on.",
                                COLOR_WARN);
                    } else {
                        setMessage("Ready — OTG is off.", COLOR_OK);
                    }
                }
            }
            setTileActionBusy(false, null);
            if (!localActionBusy) {
                updateToggleLabel();
            }
            // The tile changed OTG state: fetch all rows/readiness again now.
            requestRefresh();
        }
    };
    private final Handler pollHandler = new Handler(Looper.getMainLooper());
    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!resumed) {
                return;
            }
            refresh(null, 0);
            pollHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    private static final class Snapshot {
        boolean cliExists;
        boolean rootGranted;
        String rootError;
        boolean statusOk;
        String statusError;
        OtgStatus status;
        Boolean state;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildLayout());
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        OtgUiSync.register(tileSyncListener);
        if (OtgUiSync.isTileInFlight()) {
            setTileActionBusy(true, OtgUiSync.tileTargetOn());
        } else if (tileActionBusy) {
            setTileActionBusy(false, null);
        }
        // Allow one fresh root attempt after the user returns from Magisk,
        // but do not immediately re-spam su if the prompt was just denied or
        // timed out.
        OtgRoot.onAppForegrounded();
        requestRefresh();
        pollHandler.removeCallbacks(pollRunnable);
        pollHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        resumed = false;
        OtgUiSync.unregister(tileSyncListener);
        pollHandler.removeCallbacks(pollRunnable);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // Pulling down/closing the notification shade may not pause/resume
        // the activity on this ROM, so refresh explicitly when focus returns.
        if (hasFocus && resumed) {
            requestRefresh();
        }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private View buildLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // The system ActionBar already shows the app title.
        root.setPadding(dp(24), dp(12), dp(24), dp(24));

        rootValue = addRow(root, "Root", true);
        moduleValue = addRow(root, "Module", true);
        operationValue = addRow(root, "Operation", true);
        stateValue = addRow(root, "OTG", true);
        guardValue = addRow(root, "Guard", true);
        usbValue = addRow(root, "USB device", true);
        powerValue = addRow(root, "External power", false);

        advancedToggle = new Button(this, null, android.R.attr.borderlessButtonStyle);
        advancedToggle.setAllCaps(false);
        advancedToggle.setText("Show advanced info");
        advancedToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        advancedToggle.setTextColor(COLOR_ACCENT);
        applyFocusBackground(advancedToggle, Color.TRANSPARENT, COLOR_FOCUS_BG);
        advancedToggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                advancedExpanded = !advancedExpanded;
                updateAdvancedView();
                ensureFocusedVisible(advancedToggle);
            }
        });
        root.addView(advancedToggle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));

        advancedView = new TextView(this);
        advancedView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        advancedView.setTypeface(Typeface.MONOSPACE);
        advancedView.setTextColor(COLOR_TEXT);
        applyFocusBackground(advancedView, 0xFFF5F5F5, COLOR_FOCUS_BG);
        advancedView.setPadding(dp(8), dp(8), dp(8), dp(8));
        advancedView.setLineSpacing(0f, 1.08f);
        advancedView.setText(lastAdvancedText);
        advancedView.setFocusable(true);
        advancedView.setFocusableInTouchMode(false);
        advancedView.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                return handleAdvancedKey(keyCode, event);
            }
        });
        advancedView.setVisibility(View.GONE);
        LinearLayout.LayoutParams advLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        advLp.bottomMargin = dp(8);
        root.addView(advancedView, advLp);

        messageView = new TextView(this);
        messageView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        messageView.setPadding(0, dp(12), 0, dp(12));
        messageView.setVisibility(View.GONE);
        root.addView(messageView);

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(1, dp(8)));
        root.addView(spacer);

        toggleButton = new Button(this);
        toggleButton.setAllCaps(false);
        toggleButton.setText("Toggle OTG");
        toggleButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        toggleButton.setTextColor(new ColorStateList(
                new int[][] { { android.R.attr.state_enabled }, {} },
                new int[] { Color.WHITE, COLOR_DISABLED_TEXT }));
        toggleButton.setBackgroundTintList(new ColorStateList(
                new int[][] {
                        { android.R.attr.state_enabled, android.R.attr.state_focused },
                        { android.R.attr.state_enabled },
                        {}
                },
                new int[] { COLOR_ACCENT_FOCUSED, COLOR_ACCENT, COLOR_DISABLED_BG }));
        toggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleOtg();
            }
        });
        LinearLayout.LayoutParams primaryLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        primaryLp.bottomMargin = dp(10);
        root.addView(toggleButton, primaryLp);

        tileButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        tileButton.setAllCaps(false);
        tileButton.setText("Add Quick Settings tile");
        tileButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tileButton.setTextColor(new ColorStateList(
                new int[][] { { android.R.attr.state_enabled }, {} },
                new int[] { COLOR_ACCENT, COLOR_DISABLED_TEXT }));
        applyFocusBackground(tileButton, Color.TRANSPARENT, COLOR_FOCUS_BG);
        tileButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                addTile();
            }
        });
        root.addView(tileButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        showRowsChecking();

        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setBackgroundColor(Color.WHITE);
        // Keep the ScrollView out of the focus chain; otherwise FocusFinder
        // can land on it instead of the next button when Advanced info is
        // expanded (the long text pushes the buttons off-screen).
        scrollView.setFocusable(false);
        scrollView.setFocusableInTouchMode(false);
        scrollView.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        scrollView.addView(root);
        return scrollView;
    }

    /** State-list background giving keyboard-focused controls a visible highlight. */
    private static void applyFocusBackground(View view, int normal, int focused) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_focused }, new ColorDrawable(focused));
        bg.addState(new int[] { android.R.attr.state_pressed }, new ColorDrawable(COLOR_FOCUS_BG));
        bg.addState(new int[] {}, new ColorDrawable(normal));
        view.setBackground(bg);
    }

    /**
     * Key handling for the focused Advanced info text: arrows/Page keys scroll
     * the outer ScrollView; at the top/bottom edge focus leaves to the adjacent
     * actionable button so the panel can never trap keypad focus.
     */
    private boolean handleAdvancedKey(int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN || !advancedExpanded || scrollView == null) {
            return false;
        }
        boolean down = keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_PAGE_DOWN;
        boolean up = keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_PAGE_UP;
        if (!down && !up) {
            return false;
        }
        View content = scrollView.getChildAt(0);
        if (content == null) {
            return false;
        }
        int maxScroll = Math.max(0, content.getHeight() - scrollView.getHeight());
        int cur = scrollView.getScrollY();
        int step = Math.max(dp(24), advancedView.getLineHeight() * 2);
        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN
                || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
            step = Math.max(dp(80), scrollView.getHeight() - dp(48));
        }
        int next = Math.max(0, Math.min(maxScroll, cur + (down ? step : -step)));
        if (next != cur) {
            scrollView.scrollTo(scrollView.getScrollX(), next);
            return true;
        }
        if (down) {
            View target = null;
            if (toggleButton.isEnabled() && toggleButton.isShown()) {
                target = toggleButton;
            } else if (tileButton.isEnabled() && tileButton.isShown()) {
                target = tileButton;
            }
            if (target != null && target.requestFocus()) {
                ensureFocusedVisible(target);
                return true;
            }
            return false;
        }
        if (advancedToggle.isShown() && advancedToggle.requestFocus()) {
            ensureFocusedVisible(advancedToggle);
            return true;
        }
        return false;
    }

    /** Scroll the focused control fully into view without touching other state. */
    private void ensureFocusedVisible(final View view) {
        if (view == null || scrollView == null || !view.isShown() || view == advancedView) {
            return;
        }
        view.post(new Runnable() {
            @Override
            public void run() {
                if (view.isShown()) {
                    view.requestRectangleOnScreen(
                            new Rect(0, 0, view.getWidth(), view.getHeight()), true);
                }
            }
        });
    }

    private TextView addRow(LinearLayout parent, String label, boolean divider) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        TextView labelView = new TextView(this);
        labelView.setText(label);
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        labelView.setTextColor(COLOR_MUTED);
        row.addView(labelView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView valueView = new TextView(this);
        valueView.setText("…");
        valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        valueView.setTypeface(Typeface.DEFAULT_BOLD);
        valueView.setTextColor(COLOR_TEXT);
        valueView.setGravity(Gravity.END);
        valueView.setMaxLines(3);
        row.addView(valueView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        parent.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        if (divider) {
            View line = new View(this);
            line.setBackgroundColor(0xFFE6E6E6);
            parent.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        }
        return valueView;
    }

    private void showRowsChecking() {
        setValue(rootValue, "…", COLOR_MUTED);
        setValue(moduleValue, "…", COLOR_MUTED);
        setValue(operationValue, "…", COLOR_MUTED);
        setValue(stateValue, "…", COLOR_MUTED);
        setValue(guardValue, "…", COLOR_MUTED);
        setValue(usbValue, "…", COLOR_MUTED);
        setValue(powerValue, "…", COLOR_MUTED);
        currentState = null;
        externalPower = null;
        moduleReady = false;
        toggleButton.setText("Toggle OTG");
        updateToggleEnabled();
        setMessage("Waiting for Magisk root prompt…", COLOR_MUTED);
    }

    private void setValue(TextView view, String text, int color) {
        view.setText(text);
        view.setTextColor(color);
    }

    private void setMessage(String text, int color) {
        if (text == null || text.isEmpty()) {
            messageView.setVisibility(View.GONE);
        } else {
            messageView.setText(text);
            messageView.setTextColor(color);
            messageView.setVisibility(View.VISIBLE);
        }
    }

    private void updateAdvancedView() {
        String label = advancedExpanded ? "Hide advanced info" : "Show advanced info";
        if (!label.contentEquals(advancedToggle.getText())) {
            advancedToggle.setText(label);
        }
        if (!lastAdvancedText.contentEquals(advancedView.getText())) {
            advancedView.setText(lastAdvancedText);
        }
        if (!advancedExpanded && advancedView.hasFocus()) {
            advancedToggle.requestFocus();
        }
        advancedView.setVisibility(advancedExpanded ? View.VISIBLE : View.GONE);
    }

    private boolean isBusy() {
        return localActionBusy || tileActionBusy;
    }

    private static boolean isFocusableTarget(View v) {
        if (v == null) {
            return false;
        }
        return v instanceof Button || v instanceof TextView;
    }

    private View getFocusedControl() {
        View v = getCurrentFocus();
        return v == advancedToggle || v == advancedView
                || v == toggleButton || v == tileButton ? v : null;
    }

    private void rememberFocusBeforeBusy() {
        if (pendingFocusView == null) {
            View focused = getFocusedControl();
            if (focused != null) {
                pendingFocusView = focused;
            }
        }
    }

    private View pickFallbackFocus() {
        if (toggleButton.isShown() && toggleButton.isEnabled()) {
            return toggleButton;
        }
        if (tileButton.isShown() && tileButton.isEnabled()) {
            return tileButton;
        }
        if (advancedToggle.isShown()) {
            return advancedToggle;
        }
        return null;
    }

    private void restoreFocusAfterBusy() {
        View target = pendingFocusView;
        pendingFocusView = null;
        if (target == null) {
            return;
        }
        if (target.isShown() && target.isEnabled() && target.isFocusable()) {
            if (getCurrentFocus() != target) {
                target.requestFocus();
            }
            ensureFocusedVisible(target);
            return;
        }
        View fallback = pickFallbackFocus();
        if (fallback != null && getFocusedControl() == null) {
            fallback.requestFocus();
            ensureFocusedVisible(fallback);
        }
    }

    /** Update visual + enabled state for a local user action. */
    private void setLocalActionBusy(boolean value) {
        boolean wasBusy = isBusy();
        if (value && !wasBusy) {
            rememberFocusBeforeBusy();
            OtgUiSync.bumpGeneration();
            refreshPending = false;
        }
        localActionBusy = value;
        if (!value) {
            tileButton.setText("Add Quick Settings tile");
        }
        applyBusyState();
        if (!value) {
            if (!tileActionBusy) {
                updateToggleLabel();
            } else {
                updateToggleEnabled();
            }
            restoreFocusAfterBusy();
        }
    }

    /** Update visual + enabled state for a Quick Settings tile toggle. */
    private void setTileActionBusy(boolean value, Boolean targetOn) {
        boolean wasBusy = isBusy();
        if (value && !wasBusy) {
            rememberFocusBeforeBusy();
        }
        tileActionBusy = value;
        if (value && !localActionBusy) {
            if (Boolean.TRUE.equals(targetOn)) {
                toggleButton.setText("Enabling…");
            } else if (Boolean.FALSE.equals(targetOn)) {
                toggleButton.setText("Disabling…");
            } else {
                toggleButton.setText("Working…");
            }
        }
        applyBusyState();
        if (!value) {
            if (!localActionBusy) {
                updateToggleLabel();
            } else {
                updateToggleEnabled();
            }
            restoreFocusAfterBusy();
        }
    }

    private void applyBusyState() {
        boolean busy = isBusy();
        tileButton.setEnabled(!busy);
        toggleButton.setAlpha(busy ? 0.6f : 1f);
        tileButton.setAlpha(busy ? 0.6f : 1f);
        updateToggleEnabled();
    }

    /**
     * Layer 1 (UI) safety: never allow enabling OTG while external power is
     * connected/unknown or while the module/analyzer is not ready. Disabling
     * is always allowed while OTG is on.
     */
    private void updateToggleEnabled() {
        boolean canDisable = Boolean.TRUE.equals(currentState);
        boolean canEnable = moduleReady && Integer.valueOf(0).equals(externalPower);
        toggleButton.setEnabled(!isBusy() && (canDisable || canEnable));
    }

    private void updateToggleLabel() {
        if (currentState == null) {
            toggleButton.setText("Toggle OTG");
        } else if (currentState) {
            toggleButton.setText("Turn OTG Off");
        } else {
            toggleButton.setText("Turn OTG On");
        }
        updateToggleEnabled();
    }

    /** Ordinary 1.5 s foreground poll; skips if busy/refreshing. */
    private void refresh(final String actionMessage, final int actionColor) {
        refreshInternal(actionMessage, actionColor, false);
    }

    /** Explicit refresh request (resume, window focus, tile action). */
    private void requestRefresh() {
        refreshInternal(null, 0, true);
    }

    private void refreshInternal(final String actionMessage, final int actionColor,
            final boolean explicit) {
        if (isBusy()) {
            return;
        }
        if (refreshing) {
            if (explicit) {
                refreshPending = true;
            }
            return;
        }
        // Status polling does not disable or gray out the action buttons.
        refreshing = true;
        refreshPending = false;
        final long gen = OtgUiSync.generation();
        OtgRoot.EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                final Snapshot snap = loadSnapshot();
                OtgRoot.MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        refreshing = false;
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (isBusy()) {
                            if (explicit) {
                                refreshPending = true;
                            }
                            return;
                        }
                        if (gen != OtgUiSync.generation()) {
                            // State changed (tile/local action) while this
                            // snapshot was loading; discard it and reload only
                            // when an explicit refresh was requested.
                            if (explicit) {
                                refreshPending = true;
                            }
                        } else {
                            applySnapshot(snap, actionMessage, actionColor);
                        }
                        if (refreshPending && resumed && !isBusy()) {
                            refreshPending = false;
                            refreshInternal(null, 0, true);
                        }
                    }
                });
            }
        });
    }

    private void toggleOtg() {
        if (isBusy()) {
            return;
        }
        // Defense in depth: the button is already disabled when external power
        // is present/unknown or readiness is missing, but refuse locally before
        // invoking the CLI too. Turning OTG off is always allowed.
        if (!Boolean.TRUE.equals(currentState)) {
            if (!Integer.valueOf(0).equals(externalPower)) {
                setMessage("External power connected — unplug before turning OTG on.", COLOR_WARN);
                Toast.makeText(MainActivity.this,
                        "Unplug charger/PC before turning OTG on.", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!moduleReady) {
                String reason = lastNotReadyReason.isEmpty()
                        ? "module/analyzer not ready" : lastNotReadyReason;
                setMessage("Cannot enable OTG: " + reason, COLOR_WARN);
                Toast.makeText(MainActivity.this,
                        "Module not ready: " + reason, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        setLocalActionBusy(true);
        if (currentState == Boolean.FALSE) {
            toggleButton.setText("Enabling…");
        } else if (currentState == Boolean.TRUE) {
            toggleButton.setText("Disabling…");
        } else {
            toggleButton.setText("Working…");
        }
        OtgRoot.EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                final OtgRoot.Result toggleRes = OtgRoot.toggle();
                final Snapshot snap = loadSnapshot();
                OtgRoot.MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        refreshPending = false;
                        if (toggleRes.ok()) {
                            String msg;
                            if (snap.state == Boolean.TRUE) {
                                msg = "OTG turned on.";
                            } else if (snap.state == Boolean.FALSE) {
                                msg = "OTG turned off.";
                            } else {
                                msg = "OTG toggled.";
                            }
                            applySnapshot(snap, msg, COLOR_OK);
                        } else {
                            String line = cleanLine(toggleRes.errorLine());
                            if (line.isEmpty()) {
                                line = "root denied?";
                            }
                            applySnapshot(snap, "Toggle failed: " + line, COLOR_ERROR);
                        }
                        setLocalActionBusy(false);
                    }
                });
            }
        });
    }

    private void addTile() {
        if (isBusy()) {
            return;
        }
        setLocalActionBusy(true);
        tileButton.setText("Adding tile…");
        OtgRoot.EXECUTOR.execute(new Runnable() {
            @Override
            public void run() {
                final OtgRoot.Result addRes = OtgRoot.addTile();
                final Snapshot snap = loadSnapshot();
                OtgRoot.MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        refreshPending = false;
                        applySnapshot(snap, null, 0);
                        if (addRes.ok()) {
                            Toast.makeText(MainActivity.this,
                                    "Quick Settings tile added", Toast.LENGTH_SHORT).show();
                        } else {
                            String line = cleanLine(addRes.errorLine());
                            if (line.isEmpty()) {
                                line = "exit " + addRes.exitCode;
                            }
                            Toast.makeText(MainActivity.this,
                                    "Could not add tile: " + line, Toast.LENGTH_LONG).show();
                        }
                        setLocalActionBusy(false);
                    }
                });
            }
        });
    }

    /** Blocking; call only on OtgRoot.EXECUTOR. */
    private Snapshot loadSnapshot() {
        Snapshot snap = new Snapshot();
        snap.cliExists = OtgRoot.cliExists();

        OtgRoot.Result rootRes = OtgRoot.checkRoot();
        snap.rootGranted = rootRes.ok() && "0".equals(firstLine(rootRes.stdout));
        if (!snap.rootGranted) {
            snap.rootError = rootRes.errorLine();
            if (snap.rootError.isEmpty()) {
                snap.rootError = "root denied";
            }
            return snap;
        }

        OtgRoot.Result statusRes = OtgRoot.status();
        if (statusRes.ok()) {
            snap.statusOk = true;
            snap.status = OtgStatus.parse(statusRes.stdout);
            snap.state = snap.status.state;
            if (snap.state == null) {
                // Tolerate a status output without a parseable state line.
                snap.state = OtgRoot.parseState(OtgRoot.state());
            }
        } else {
            snap.statusError = statusRes.errorLine();
        }
        return snap;
    }

    /** Must be called on the main thread. */
    private void applySnapshot(Snapshot snap, String actionMessage, int actionColor) {
        final View focusBefore = getFocusedControl();
        OtgStatus st = snap.status;
        boolean isDirect = st != null && st.isDirect();
        boolean isKoShim = st != null && st.isKoShim();
        boolean legacy = st != null && st.isLegacy();
        boolean analysisFailed = st != null && st.isAnalysisFailed();
        boolean analysisIncomplete = st != null && st.isAnalysisIncomplete();
        boolean analysisBusy = st != null && st.isAnalysisPendingOrRunning();
        boolean kernelNotLoaded = st != null && Boolean.FALSE.equals(st.kernelLoaded);

        // Root
        if (snap.rootGranted) {
            setValue(rootValue, "Granted", COLOR_OK);
        } else {
            setValue(rootValue, "Not granted", COLOR_ERROR);
        }

        // Module (CLI present, backend/analyzer ready)
        boolean ready = false;
        String notReadyReason = "";
        if (!snap.cliExists) {
            setValue(moduleValue, "Missing", COLOR_ERROR);
            notReadyReason = "qin-otg CLI missing (module not installed)";
        } else if (!snap.rootGranted) {
            setValue(moduleValue, "Available", COLOR_TEXT);
            notReadyReason = "root not granted";
        } else if (!snap.statusOk) {
            setValue(moduleValue, "Unavailable", COLOR_WARN);
            notReadyReason = "cannot read qin-otg status";
        } else if (isDirect) {
            setValue(moduleValue, "Available", COLOR_OK);
            ready = true;
        } else if (isKoShim) {
            if (st.isAnalysisOk()) {
                if (kernelNotLoaded) {
                    setValue(moduleValue, "Initializing", COLOR_WARN);
                    notReadyReason = "kernel module not loaded yet";
                } else {
                    setValue(moduleValue, "Available", COLOR_OK);
                    ready = true;
                }
            } else if (analysisBusy) {
                setValue(moduleValue, "Initializing", COLOR_WARN);
                notReadyReason = "analyzer is running";
            } else if (analysisIncomplete) {
                setValue(moduleValue, "Unavailable", COLOR_WARN);
                notReadyReason = "kernel analysis incomplete";
            } else if (analysisFailed) {
                setValue(moduleValue, "Unavailable", COLOR_ERROR);
                notReadyReason = "kernel analysis/load failed";
            } else {
                // ko-shim without a usable analysis line: treat as failed closed.
                setValue(moduleValue, "Unavailable", COLOR_WARN);
                notReadyReason = "analysis status missing";
            }
        } else if (legacy) {
            if (kernelNotLoaded) {
                setValue(moduleValue, "Missing", COLOR_ERROR);
                notReadyReason = "legacy kernel trigger not loaded";
            } else {
                setValue(moduleValue, "Available", COLOR_OK);
                ready = true;
            }
        } else if (st != null) {
            // New module reports an ambiguous/unknown backend; fail closed.
            setValue(moduleValue, "Unavailable", COLOR_ERROR);
            notReadyReason = "kernel backend interface ambiguous";
        } else {
            setValue(moduleValue, "Unavailable", COLOR_WARN);
            notReadyReason = "module status unavailable";
        }

        // Operation (backend)
        if (st == null) {
            setValue(operationValue, "Unknown", COLOR_MUTED);
        } else if (isDirect) {
            setValue(operationValue, "Direct", COLOR_OK);
        } else if (isKoShim) {
            setValue(operationValue, "ko-shim", COLOR_TEXT);
        } else {
            setValue(operationValue, "Unknown", legacy ? COLOR_MUTED : COLOR_WARN);
        }

        // OTG state
        boolean guardActive = st != null && st.guardRunning == Boolean.TRUE;
        if (snap.state == null) {
            setValue(stateValue, "Unknown", snap.statusOk ? COLOR_WARN : COLOR_MUTED);
        } else if (snap.state) {
            setValue(stateValue, guardActive ? "On (guard active)" : "On", COLOR_OK);
        } else {
            setValue(stateValue, "Off", COLOR_TEXT);
        }

        // Guard / background monitor
        if (!snap.rootGranted || !snap.statusOk) {
            setValue(guardValue, "Waiting", COLOR_MUTED);
        } else if (snap.state == Boolean.FALSE) {
            setValue(guardValue, "Off", COLOR_TEXT);
        } else if (st.guardRunning == Boolean.TRUE) {
            setValue(guardValue, "Active", COLOR_OK);
        } else if (st.guardRunning == Boolean.FALSE) {
            setValue(guardValue, "Not running", COLOR_WARN);
        } else {
            setValue(guardValue, "Waiting", COLOR_MUTED);
        }

        // USB device(s)
        if (st != null && !st.usbDevices.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < st.usbDevices.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(st.usbDevices.get(i));
            }
            setValue(usbValue, sb.toString(), COLOR_TEXT);
        } else if (snap.statusOk) {
            setValue(usbValue, "None", COLOR_MUTED);
        } else {
            setValue(usbValue, "Unknown", COLOR_MUTED);
        }

        // External power / charger
        if (st != null && st.externalPower != null) {
            if (st.externalPower.intValue() == 1) {
                setValue(powerValue, "Connected (charger/PC)", COLOR_WARN);
            } else {
                setValue(powerValue, "None", COLOR_MUTED);
            }
        } else {
            setValue(powerValue, "Unknown", COLOR_MUTED);
        }

        // Advanced info (expansion state is preserved across polling).
        lastAdvancedText = buildAdvancedText(st, snap.statusOk);
        updateAdvancedView();

        // Primary action label/state (keep the in-flight state while an action runs)
        currentState = snap.state;
        if (snap.state != null) {
            OtgUiSync.setLastKnownState(snap.state);
        }
        externalPower = (st != null) ? st.externalPower : null;
        moduleReady = snap.rootGranted && snap.statusOk && ready;
        lastNotReadyReason = notReadyReason;
        if (!isBusy()) {
            updateToggleLabel();
        } else {
            updateToggleEnabled();
        }

        // One concise summary/error line, only when there is something to say.
        String msg;
        int color;
        if (!snap.cliExists) {
            msg = "Module missing: install the qin_otg Magisk module.";
            color = COLOR_ERROR;
        } else if (!snap.rootGranted) {
            msg = "Root not granted — allow Qin OTG in Magisk, then return here.";
            color = COLOR_ERROR;
        } else if (!snap.statusOk) {
            String err = cleanLine(snap.statusError);
            if (err.isEmpty()) {
                err = "qin-otg status failed";
            }
            msg = "Cannot read status: " + err;
            color = COLOR_ERROR;
        } else if (isKoShim && analysisFailed) {
            msg = "Kernel analysis/load failed: " + reasonOr(st, "unknown error");
            color = COLOR_ERROR;
        } else if (isKoShim && analysisIncomplete) {
            String missing = st.missing != null && !st.missing.isEmpty()
                    && !"none".equalsIgnoreCase(st.missing)
                    ? " (missing: " + st.missing + ")" : "";
            msg = "Module unavailable: " + reasonOr(st, "analysis incomplete") + missing;
            color = COLOR_WARN;
        } else if (isKoShim && analysisBusy) {
            msg = "Initializing — analyzer is running…";
            color = COLOR_WARN;
        } else if (st != null && !isDirect && !isKoShim && !legacy) {
            msg = "Module unavailable: " + reasonOr(st, "ambiguous kernel backend interface");
            color = COLOR_ERROR;
        } else if (st != null && isKoShim && st.isAnalysisOk() && kernelNotLoaded) {
            msg = "Module unavailable: kernel trigger not loaded yet.";
            color = COLOR_WARN;
        } else if (legacy && kernelNotLoaded) {
            msg = "Module unavailable: kernel trigger not loaded.";
            color = COLOR_ERROR;
        } else if (actionMessage != null && !actionMessage.isEmpty()) {
            msg = actionMessage;
            color = actionColor;
        } else if (isKoShim && !st.isAnalysisOk()) {
            msg = "Module unavailable: analysis status missing.";
            color = COLOR_WARN;
        } else if (snap.state == null) {
            msg = "OTG state unknown.";
            color = COLOR_WARN;
        } else if (st != null && st.externalPower != null
                && st.externalPower.intValue() == 1) {
            msg = "External power connected — unplug before turning OTG on.";
            color = COLOR_WARN;
        } else if (snap.state) {
            if (guardActive) {
                msg = "OTG on — guard active.";
                color = COLOR_OK;
            } else {
                msg = "OTG on — guard not running.";
                color = COLOR_WARN;
            }
        } else if (isDirect) {
            msg = "Ready — direct in-tree control, OTG is off.";
            color = COLOR_OK;
        } else {
            msg = "Ready — OTG is off.";
            color = COLOR_OK;
        }
        setMessage(msg, color);

        // Polling/layout updates must not steal or drop keypad focus, and the
        // focused control must stay reachable on the small screen.
        if (focusBefore != null) {
            if (focusBefore.isShown() && focusBefore.isEnabled() && focusBefore.isFocusable()) {
                if (getCurrentFocus() != focusBefore) {
                    focusBefore.requestFocus();
                }
                ensureFocusedVisible(focusBefore);
            } else {
                View fallback = pickFallbackFocus();
                if (fallback != null && getFocusedControl() == null) {
                    fallback.requestFocus();
                    ensureFocusedVisible(fallback);
                }
            }
        }
    }

    private static String reasonOr(OtgStatus st, String fallback) {
        if (st != null && st.analysisMessage != null && !st.analysisMessage.isEmpty()) {
            return st.analysisMessage;
        }
        return fallback;
    }

    private static String buildAdvancedText(OtgStatus st, boolean statusOk) {
        if (st == null) {
            return statusOk ? "No analyzer/kernel details reported." : "Status unavailable.";
        }
        StringBuilder sb = new StringBuilder();
        String op;
        if (st.isDirect()) {
            op = "Direct";
        } else if (st.isKoShim()) {
            op = "ko-shim";
        } else if (st.isLegacy()) {
            op = "Unknown (legacy module; no analyzer info)";
        } else {
            op = "Unknown";
        }
        line(sb, "Operation", op);
        String analysis = st.analysis != null ? st.analysis : (st.isDirect() ? "n/a" : "Unknown");
        line(sb, "Analysis", analysis);
        line(sb, "Reason", dash(reasonOr(st, "-")));
        line(sb, "Missing", dash(st.missing));
        line(sb, "Load result", dash(st.loadStatus));
        line(sb, "Kernel release", dash(st.kernelRelease));
        line(sb, "Kernel version", dash(st.kernelVersion));
        line(sb, "Kernel base", dash(st.kernelBase));
        line(sb, "Vermagic", dash(st.vermagic));
        line(sb, "module_layout CRC", dash(st.moduleLayoutCrc));
        line(sb, "this_module size", dash(st.thisModuleSize));
        sb.append("Addresses:\n");
        if (st.addresses.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (Map.Entry<String, String> e : st.addresses.entrySet()) {
                sb.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
            }
        }
        sb.append("Hashes:\n");
        sb.append("  image: ").append(dash(st.imageSha256)).append('\n');
        sb.append("  template: ").append(dash(st.templateSha256)).append('\n');
        sb.append("  patched: ").append(dash(st.patchedSha256)).append('\n');
        line(sb, "Analyzer version", dash(st.analyzerVersion));
        line(sb, "Analysis timestamp", dash(st.analysisTimestamp));
        String moduleLine;
        if (st.kernelOption != null) {
            moduleLine = "in-tree (option=" + st.kernelOption + ")";
        } else if (st.kernelLoaded == Boolean.TRUE) {
            moduleLine = "loaded";
        } else if (st.kernelLoaded == Boolean.FALSE) {
            moduleLine = "not loaded";
        } else {
            moduleLine = "-";
        }
        line(sb, "Kernel interface", moduleLine);
        return sb.toString().trim();
    }

    private static void line(StringBuilder sb, String key, String value) {
        sb.append(key).append(": ").append(value == null || value.isEmpty() ? "-" : value).append('\n');
    }

    private static String dash(String s) {
        return (s == null || s.isEmpty()) ? "-" : s;
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        int nl = t.indexOf('\n');
        if (nl >= 0) {
            t = t.substring(0, nl).trim();
        }
        return t;
    }

    private static String cleanLine(String s) {
        if (s == null) {
            return "";
        }
        String t = firstLine(s);
        if (t.startsWith("qin-otg:")) {
            t = t.substring("qin-otg:".length()).trim();
        }
        if (t.length() > 180) {
            t = t.substring(0, 177) + "...";
        }
        return t;
    }
}
