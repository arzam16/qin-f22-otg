// SPDX-License-Identifier: MIT
package org.qin.f22.otg;

import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Runs the Magisk module CLI (/system/bin/qin-otg) as root via a single
 * persistent su shell shared by the whole app process.
 *
 * Contract with the module CLI:
 *   qin-otg state   -> stdout "on" or "off" (exit 0)
 *   qin-otg toggle  -> toggles host/device mode (exit 0 success, nonzero refusal)
 *   qin-otg status  -> human-readable details
 *
 * All calls are blocking and MUST be made off the main thread; use
 * {@link #EXECUTOR} for that. Results are posted back with {@link #MAIN}.
 *
 * A persistent root shell is used so Magisk's "granted superuser rights" toast
 * appears at most once per app process lifetime, not on every 1.5s UI poll or
 * tile click. Commands are serialized with a global lock; each command is
 * framed with a unique nonce marker carrying the shell exit status, and
 * dedicated daemon reader threads drain stdout/stderr continuously so large
 * outputs cannot deadlock. Timeouts or an unexpected shell exit kill/reset the
 * shell; the next call respawns it lazily.
 */
final class OtgRoot {
    static final String CLI = "/system/bin/qin-otg";
    static final String TILE_COMPONENT = "org.qin.f22.otg/.OtgTileService";
    static final long DEFAULT_TIMEOUT_MS = 60000L;

    static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Single serial worker for all root invocations in this app process. */
    static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "qin-otg-root");
            t.setDaemon(true);
            return t;
        }
    });

    /** Guards the singleton shell and serializes commands across all callers. */
    private static final Object LOCK = new Object();
    private static Shell sShell;
    private static long sNextNonce = 1L;

    /**
     * When a root shell dies before running our command (e.g. Magisk denied
     * the request or its 10 s prompt timed out and remembered "Forever" deny),
     * pause automatic respawns so the 1 s tile / 1.5 s activity polling does
     * not spawn su repeatedly and make Magisk emit a denial toast every tick.
     * An explicit user action or returning to the app after a short grace
     * period clears the pause so a grant made in Magisk is picked up promptly.
     */
    private static long sBackoffUntilNanos;
    private static long sLastShellFailureNanos;
    private static boolean sHasShellFailure;
    private static final long SHELL_FAILURE_BACKOFF_NS = TimeUnit.SECONDS.toNanos(30);
    private static final long FOREGROUND_RETRY_GRACE_NS = TimeUnit.MILLISECONDS.toNanos(2500);
    private static final String ROOT_DENIED_REASON =
            "root not granted (Magisk denied or prompt timed out)";

    private OtgRoot() {
    }

    static final class Result {
        final int exitCode;
        final String stdout;
        final String stderr;
        final boolean timedOut;
        final String spawnError;

        Result(int exitCode, String stdout, String stderr, boolean timedOut, String spawnError) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.timedOut = timedOut;
            this.spawnError = spawnError;
        }

        boolean ok() {
            return spawnError == null && !timedOut && exitCode == 0;
        }

        /** First non-empty line of stderr, or "" if none. */
        String errorLine() {
            if (spawnError != null) {
                return spawnError;
            }
            if (timedOut) {
                return "timed out (root prompt?)";
            }
            String s = stderr.trim();
            if (s.isEmpty()) {
                return "";
            }
            int nl = s.indexOf('\n');
            if (nl >= 0) {
                s = s.substring(0, nl).trim();
            }
            if (s.length() > 160) {
                s = s.substring(0, 157) + "...";
            }
            return s;
        }
    }

    private static String suBinary() {
        File f = new File("/system/bin/su");
        if (f.exists() && f.canExecute()) {
            return f.getAbsolutePath();
        }
        return "su";
    }

    /** One command in flight inside the persistent shell. */
    private static final class Command {
        final String outPrefix;
        final String errPrefix;
        final StringBuilder stdout = new StringBuilder();
        final StringBuilder stderr = new StringBuilder();
        boolean outDone;
        boolean errDone;
        Integer exitCode;

        Command(String nonce) {
            this.outPrefix = "__QIN_OUT_" + nonce + "__";
            this.errPrefix = "__QIN_ERR_" + nonce + "__";
        }
    }

    /** Persistent root shell process plus its continuous stdout/stderr drainers. */
    private static final class Shell {
        final Process proc;
        final OutputStream stdin;
        final Object lock = new Object();
        Command active;
        boolean dead;
        String deadReason;

        Shell() throws IOException {
            ProcessBuilder pb = new ProcessBuilder(suBinary());
            pb.redirectErrorStream(false);
            proc = pb.start();
            stdin = proc.getOutputStream();
            startReader(proc.getInputStream(), false);
            startReader(proc.getErrorStream(), true);
        }

        private void startReader(final InputStream in, final boolean isErr) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    drain(in, isErr);
                }
            }, isErr ? "qin-otg-su-stderr" : "qin-otg-su-stdout");
            t.setDaemon(true);
            t.start();
        }

        private void drain(InputStream in, boolean isErr) {
            StringBuilder buf = new StringBuilder();
            // Keep enough trailing chars to detect a marker split across reads.
            int maxPrefix = 128;
            try {
                InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
                char[] tmp = new char[1024];
                int n;
                while ((n = reader.read(tmp)) >= 0) {
                    synchronized (lock) {
                        Command c = active;
                        if (c == null || dead) {
                            continue;
                        }
                        String prefix = isErr ? c.errPrefix : c.outPrefix;
                        if (prefix.length() > maxPrefix) {
                            maxPrefix = prefix.length();
                        }
                        buf.append(tmp, 0, n);

                        int idx = buf.indexOf(prefix);
                        if (idx >= 0) {
                            int lineEnd = buf.indexOf("\n", idx + prefix.length());
                            if (lineEnd >= 0) {
                                StringBuilder out = isErr ? c.stderr : c.stdout;
                                out.append(buf, 0, idx);
                                int rc = parseRc(buf.substring(
                                        idx + prefix.length(), lineEnd));
                                buf.setLength(0);
                                if (isErr) {
                                    c.errDone = true;
                                } else {
                                    c.outDone = true;
                                }
                                if (c.exitCode == null && rc >= 0) {
                                    c.exitCode = Integer.valueOf(rc);
                                }
                                lock.notifyAll();
                                continue;
                            }
                            // Marker prefix seen but newline not yet received;
                            // keep the whole tail buffered until more arrives.
                            continue;
                        }

                        // Flush all but a possible partial marker suffix.
                        int keep = maxPrefix - 1;
                        if (keep < 0) {
                            keep = 0;
                        }
                        if (buf.length() > keep) {
                            int flush = buf.length() - keep;
                            StringBuilder out = isErr ? c.stderr : c.stdout;
                            out.append(buf, 0, flush);
                            buf.delete(0, flush);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Stream closed: handled as EOF below.
            }
            synchronized (lock) {
                Command c = active;
                if (c != null && buf.length() > 0) {
                    StringBuilder out = isErr ? c.stderr : c.stdout;
                    out.append(buf);
                }
                if (!dead) {
                    dead = true;
                    deadReason = "root shell exited unexpectedly";
                }
                lock.notifyAll();
            }
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static int parseRc(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static String buildScript(String shellCommand, Command c) {
        // Execute the command in a subshell, then emit nonce-tagged end markers
        // on stdout and stderr carrying its exit status. The nonce makes the
        // markers collision-free with command output.
        return "( " + shellCommand + "\n); __qin_rc=$?; "
                + "printf '" + c.outPrefix + "%d\\n' \"$__qin_rc\"; "
                + "printf '" + c.errPrefix + "%d\\n' \"$__qin_rc\" >&2\n";
    }

    private static void destroyShell(Shell shell) {
        if (shell == null) {
            return;
        }
        synchronized (shell.lock) {
            shell.dead = true;
            shell.active = null;
            shell.lock.notifyAll();
        }
        try {
            shell.stdin.close();
        } catch (Exception ignored) {
        }
        try {
            shell.proc.destroy();
            if (!shell.proc.waitFor(500, TimeUnit.MILLISECONDS)) {
                shell.proc.destroyForcibly();
            }
        } catch (Exception ignored) {
            try {
                shell.proc.destroyForcibly();
            } catch (Exception ignored2) {
            }
        }
        try {
            shell.proc.getInputStream().close();
        } catch (Exception ignored) {
        }
        try {
            shell.proc.getErrorStream().close();
        } catch (Exception ignored) {
        }
    }

    private static void noteShellFailureLocked(long now) {
        sLastShellFailureNanos = now;
        sHasShellFailure = true;
        sBackoffUntilNanos = now + SHELL_FAILURE_BACKOFF_NS;
    }

    /**
     * Called when the launcher activity resumes. If the last shell failure was
     * not just caused by the Magisk prompt closing, allow one fresh root
     * attempt (e.g. after the user granted access in the Magisk app).
     */
    static void onAppForegrounded() {
        synchronized (LOCK) {
            if (!sHasShellFailure) {
                return;
            }
            long now = System.nanoTime();
            if (now - sLastShellFailureNanos >= FOREGROUND_RETRY_GRACE_NS) {
                sBackoffUntilNanos = 0;
            }
        }
    }

    /** Explicit user actions (toggle/add tile) may retry root despite backoff. */
    static void clearBackoffForUserAction() {
        synchronized (LOCK) {
            sBackoffUntilNanos = 0;
        }
    }

    /** Execute a shell command as root. Blocking; never call on the main thread. */
    static Result run(String shellCommand, long timeoutMs) {
        long effectiveTimeout = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
        synchronized (LOCK) {
            Shell shell = sShell;
            if (shell != null && shell.dead) {
                destroyShell(shell);
                sShell = null;
                shell = null;
            }
            if (shell == null && System.nanoTime() < sBackoffUntilNanos) {
                return new Result(-1, "", "", false, ROOT_DENIED_REASON);
            }
            if (shell == null) {
                try {
                    shell = new Shell();
                } catch (Exception e) {
                    noteShellFailureLocked(System.nanoTime());
                    return new Result(-1, "", "", false,
                            "cannot start su: " + e.getMessage());
                }
                sShell = shell;
            }
            String nonce = Long.toHexString(System.nanoTime()) + "x" + (sNextNonce++);
            Command cmd = new Command(nonce);
            String script = buildScript(shellCommand, cmd);
            boolean writeFailed = false;
            String writeError = null;
            boolean timedOut = false;

            synchronized (shell.lock) {
                shell.active = cmd;
                try {
                    shell.stdin.write(script.getBytes(StandardCharsets.UTF_8));
                    shell.stdin.flush();
                } catch (IOException e) {
                    writeFailed = true;
                    writeError = "cannot write to root shell: " + e.getMessage();
                }
                if (!writeFailed) {
                    long deadline = System.nanoTime()
                            + TimeUnit.MILLISECONDS.toNanos(effectiveTimeout);
                    while (!shell.dead && !(cmd.outDone && cmd.errDone)) {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0L) {
                            timedOut = true;
                            break;
                        }
                        try {
                            long ms = remaining / 1000000L;
                            int ns = (int) (remaining % 1000000L);
                            shell.lock.wait(ms, ns);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            timedOut = true;
                            break;
                        }
                    }
                }
            }

            String out;
            String err;
            int exit;
            synchronized (shell.lock) {
                out = cmd.stdout.toString();
                err = cmd.stderr.toString();
                exit = cmd.exitCode != null ? cmd.exitCode.intValue() : -1;
                shell.active = null;
            }

            if (writeFailed) {
                destroyShell(shell);
                sShell = null;
                noteShellFailureLocked(System.nanoTime());
                return new Result(-1, out, err, false, writeError);
            }
            if (timedOut) {
                destroyShell(shell);
                sShell = null;
                noteShellFailureLocked(System.nanoTime());
                return new Result(-1, out, err, true, null);
            }
            boolean shellDead;
            synchronized (shell.lock) {
                shellDead = shell.dead;
            }
            if (!(cmd.outDone && cmd.errDone)) {
                destroyShell(shell);
                sShell = null;
                noteShellFailureLocked(System.nanoTime());
                return new Result(-1, out, err, false, ROOT_DENIED_REASON);
            }
            if (shellDead) {
                // Both markers arrived, but the shell is gone (e.g. su exited
                // right after); return this result and respawn on the next call.
                destroyShell(shell);
                sShell = null;
            }
            sBackoffUntilNanos = 0;
            sHasShellFailure = false;
            return new Result(exit, out, err, false, null);
        }
    }

    /** Parse "on"/"off" stdout from a state result; null when unavailable. */
    static Boolean parseState(Result r) {
        if (r == null || !r.ok()) {
            return null;
        }
        String s = r.stdout.trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) {
            s = s.substring(0, nl).trim();
        }
        if ("on".equals(s)) {
            return Boolean.TRUE;
        }
        if ("off".equals(s)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /** True if the Magisk module CLI is present and executable (no root needed). */
    static boolean cliExists() {
        File f = new File(CLI);
        return f.exists() && f.canExecute();
    }

    /** Check that su works and yields uid 0. Blocking. */
    static Result checkRoot() {
        return run("id -u", DEFAULT_TIMEOUT_MS);
    }

    static Result state() {
        return run(CLI + " state", DEFAULT_TIMEOUT_MS);
    }

    static Result toggle() {
        clearBackoffForUserAction();
        return run(CLI + " toggle", DEFAULT_TIMEOUT_MS);
    }

    static Result status() {
        return run(CLI + " status", DEFAULT_TIMEOUT_MS);
    }

    static Result addTile() {
        // Remove then re-add so SystemUI rebuilds the tile list even if the
        // secure setting already contains the component from an earlier boot
        // (when the app may not have been installed yet, leaving a stale entry
        // that makes a plain add-tile a no-op and the tile invisible).
        clearBackoffForUserAction();
        return run("cmd statusbar remove-tile " + TILE_COMPONENT
                + " >/dev/null 2>&1; cmd statusbar add-tile " + TILE_COMPONENT,
                DEFAULT_TIMEOUT_MS);
    }

    /** Query state and return Boolean.TRUE/FALSE, or null on error. Blocking. */
    static Boolean queryState() {
        return parseState(state());
    }

    /** Close the persistent root shell, if any. Blocking; call off main thread. */
    static void shutdown() {
        synchronized (LOCK) {
            Shell shell = sShell;
            sShell = null;
            destroyShell(shell);
        }
    }
}
