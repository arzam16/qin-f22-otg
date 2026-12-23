// SPDX-License-Identifier: MIT
package org.qin.f22.otg;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tolerant parser for `qin-otg status` output (dual backend + legacy
 * pre-diagnostics status). Missing or malformed lines just leave the
 * corresponding field null/empty; nothing throws.
 *
 * Core lines:
 *   state: on|off
 *   guard: running (pid N)|stopped
 *   operation: direct|ko-shim|unknown
 *   kernel module: loaded (action=N)|not loaded|in-tree (option=N)
 *   vbus_on: Y|N|n/a
 *   external power: 0|1|unknown (...)
 *   usb devices: none
 *   usb devices:
 *     1-1 vid:pid product
 *   power/control: ...
 * Analyzer lines (ko-shim):
 *   analysis: ok|pending|running|incomplete|failed
 *   analysis message: ...
 *   missing: ...
 *   analyzer version: ...
 *   analysis timestamp: ...
 *   kernel release: ...
 *   kernel version: ...
 *   image sha256: ...
 *   kernel base: ...
 *   vermagic: ...
 *   module_layout crc: ...
 *   this_module size: ...
 *   template sha256: ...
 *   patched sha256: ...
 *   address <name>: 0x...
 *   load status: ...
 */
final class OtgStatus {
    private static final Pattern VID_PID = Pattern.compile("([0-9a-fA-F]{4}:[0-9a-fA-F]{4})");

    Boolean state;          // TRUE = on, FALSE = off, null = unknown/missing
    Boolean guardRunning;   // TRUE = running, FALSE = stopped, null = unknown/missing
    Boolean kernelLoaded;   // TRUE = loaded, FALSE = not loaded, null = unknown/missing
    Integer kernelOption;   // in-tree option=N in direct mode, null otherwise
    Integer externalPower;  // 1 = connected, 0 = none, null = unknown/missing

    String operation;       // "direct", "ko-shim", "unknown" (normalized); null = legacy/absent
    String operationRaw;    // raw value after colon, null if absent
    String analysis;        // normalized ok/pending/running/incomplete/failed/n-a; null = absent
    String analysisMessage;
    String missing;
    String loadStatus;
    String analyzerVersion;
    String analysisTimestamp;
    String kernelRelease;
    String kernelVersion;
    String kernelBase;
    String imageSha256;
    String vermagic;
    String moduleLayoutCrc;
    String thisModuleSize;
    String templateSha256;
    String patchedSha256;
    final Map<String, String> addresses = new LinkedHashMap<>();
    final List<String> usbDevices = new ArrayList<>();

    private OtgStatus() {
    }

    static OtgStatus parse(String text) {
        OtgStatus s = new OtgStatus();
        if (text == null) {
            return s;
        }
        String[] lines = text.split("\\r?\\n");
        boolean inUsb = false;
        for (String raw : lines) {
            if (raw == null) {
                continue;
            }
            boolean indented = raw.length() > 0 && (raw.charAt(0) == ' ' || raw.charAt(0) == '\t');
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (inUsb) {
                if (indented) {
                    String dev = formatDevice(line);
                    if (!dev.isEmpty()) {
                        s.usbDevices.add(dev);
                    }
                    continue;
                }
                inUsb = false;
            }
            String lower = line.toLowerCase();
            if (lower.startsWith("state:")) {
                String v = valueAfterColon(line);
                if ("on".equalsIgnoreCase(v)) {
                    s.state = Boolean.TRUE;
                } else if ("off".equalsIgnoreCase(v)) {
                    s.state = Boolean.FALSE;
                }
            } else if (lower.startsWith("guard:")) {
                String v = valueAfterColon(line).toLowerCase();
                if (v.contains("running")) {
                    s.guardRunning = Boolean.TRUE;
                } else if (v.contains("stopped")) {
                    s.guardRunning = Boolean.FALSE;
                }
            } else if (lower.startsWith("operation:")) {
                String v = valueAfterColon(line);
                s.operationRaw = v;
                String lv = v.toLowerCase();
                if (lv.equals("direct")) {
                    s.operation = "direct";
                } else if (lv.equals("ko-shim")) {
                    s.operation = "ko-shim";
                } else if (lv.equals("unknown") || lv.equals("ambiguous") || !lv.isEmpty()) {
                    s.operation = "unknown";
                }
            } else if (lower.startsWith("kernel module:")) {
                String v = valueAfterColon(line).toLowerCase();
                // Check "not loaded" first: it also contains "loaded".
                if (v.contains("not loaded")) {
                    s.kernelLoaded = Boolean.FALSE;
                } else if (v.contains("loaded")) {
                    s.kernelLoaded = Boolean.TRUE;
                } else if (v.contains("in-tree") || v.contains("available")) {
                    s.kernelLoaded = Boolean.TRUE;
                }
                Matcher opt = Pattern.compile("option\\s*=\\s*(-?\\d+)").matcher(v);
                if (opt.find()) {
                    try {
                        s.kernelOption = Integer.valueOf(opt.group(1));
                    } catch (NumberFormatException ignored) {
                    }
                }
            } else if (lower.startsWith("external power:")) {
                String v = valueAfterColon(line).toLowerCase();
                if (v.startsWith("1")) {
                    s.externalPower = Integer.valueOf(1);
                } else if (v.startsWith("0")) {
                    s.externalPower = Integer.valueOf(0);
                } else {
                    s.externalPower = null;
                }
            } else if (lower.startsWith("analysis message:")) {
                s.analysisMessage = valueAfterColon(line);
            } else if (lower.startsWith("analysis timestamp:")) {
                s.analysisTimestamp = valueAfterColon(line);
            } else if (lower.startsWith("analysis:")) {
                String v = valueAfterColon(line).toLowerCase();
                if (v.equals("n/a") || v.equals("na") || v.startsWith("n/a")) {
                    s.analysis = "n/a";
                } else {
                    s.analysis = v;
                }
            } else if (lower.startsWith("missing:")) {
                s.missing = valueAfterColon(line);
            } else if (lower.startsWith("load status:")) {
                s.loadStatus = valueAfterColon(line);
            } else if (lower.startsWith("analyzer version:")) {
                s.analyzerVersion = valueAfterColon(line);
            } else if (lower.startsWith("kernel release:")) {
                s.kernelRelease = valueAfterColon(line);
            } else if (lower.startsWith("kernel version:")) {
                s.kernelVersion = valueAfterColon(line);
            } else if (lower.startsWith("kernel base:")) {
                s.kernelBase = valueAfterColon(line);
            } else if (lower.startsWith("image sha256:")) {
                s.imageSha256 = valueAfterColon(line);
            } else if (lower.startsWith("vermagic:")) {
                s.vermagic = valueAfterColon(line);
            } else if (lower.startsWith("module_layout crc:")) {
                s.moduleLayoutCrc = valueAfterColon(line);
            } else if (lower.startsWith("this_module size:")) {
                s.thisModuleSize = valueAfterColon(line);
            } else if (lower.startsWith("template sha256:")) {
                s.templateSha256 = valueAfterColon(line);
            } else if (lower.startsWith("patched sha256:")) {
                s.patchedSha256 = valueAfterColon(line);
            } else if (lower.startsWith("address ")) {
                String body = line.substring("address ".length());
                int i = body.indexOf(':');
                if (i > 0 && i + 1 < body.length()) {
                    String name = body.substring(0, i).trim();
                    String addr = body.substring(i + 1).trim();
                    if (!name.isEmpty() && !addr.isEmpty()) {
                        s.addresses.put(name, addr);
                    }
                }
            } else if (lower.startsWith("usb devices:")) {
                String rest = valueAfterColon(line);
                if (rest.isEmpty()) {
                    inUsb = true;
                } else if (!"none".equalsIgnoreCase(rest)) {
                    String dev = formatDevice(rest);
                    if (!dev.isEmpty()) {
                        s.usbDevices.add(dev);
                    }
                }
            }
        }
        return s;
    }

    /** True when the status comes from a pre-diagnostics module (no operation/analysis lines). */
    boolean isLegacy() {
        return operation == null && analysis == null;
    }

    boolean isDirect() {
        return "direct".equals(operation);
    }

    boolean isKoShim() {
        return "ko-shim".equals(operation);
    }

    boolean isAnalysisOk() {
        return "ok".equals(analysis);
    }

    boolean isAnalysisPendingOrRunning() {
        return "pending".equals(analysis) || "running".equals(analysis) || "initializing".equals(analysis);
    }

    boolean isAnalysisIncomplete() {
        return "incomplete".equals(analysis);
    }

    boolean isAnalysisFailed() {
        return "failed".equals(analysis);
    }

    private static String valueAfterColon(String line) {
        int i = line.indexOf(':');
        if (i < 0 || i + 1 >= line.length()) {
            return "";
        }
        return line.substring(i + 1).trim();
    }

    /** "1-1 046d:c08b G502 HERO" -> "G502 HERO (046d:c08b)". */
    private static String formatDevice(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        Matcher m = VID_PID.matcher(trimmed);
        if (!m.find()) {
            return trimmed;
        }
        String vidpid = m.group(1);
        String after = trimmed.substring(m.end()).trim();
        if (!after.isEmpty()) {
            return after + " (" + vidpid + ")";
        }
        return vidpid;
    }
}
