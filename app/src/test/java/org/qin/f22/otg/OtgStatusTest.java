// SPDX-License-Identifier: MIT
package org.qin.f22.otg;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class OtgStatusTest {
    @Test
    public void parsesDirectBackend() {
        String direct = "state: off\n"
                + "guard: stopped\n"
                + "operation: direct\n"
                + "kernel module: in-tree (option=0)\n"
                + "vbus_on: N\n"
                + "external power: 0 (power_supply/usb online=0, ac online=0, charger online=0)\n"
                + "usb devices: none\n"
                + "analysis: n/a\n"
                + "analysis message: direct in-tree control (no analyzer/ko-shim needed)\n"
                + "missing: none\n"
                + "load status: n/a (in-tree)\n";
        OtgStatus d = OtgStatus.parse(direct);
        assertEquals("direct operation", "direct", d.operation);
        assertTrue("direct isDirect", d.isDirect());
        assertFalse("direct not legacy", d.isLegacy());
        assertEquals("direct analysis", "n/a", d.analysis);
        assertEquals("direct option", Integer.valueOf(0), d.kernelOption);
        assertTrue("direct kernel available", Boolean.TRUE.equals(d.kernelLoaded));
        assertEquals("direct state", Boolean.FALSE, d.state);
        assertEquals("direct power", Integer.valueOf(0), d.externalPower);
    }

    @Test
    public void parsesKoShimBackendOk() {
        String koOk = "state: off\n"
                + "operation: ko-shim\n"
                + "kernel module: loaded (action=0)\n"
                + "external power: 0 (power_supply/usb online=0, ac online=0, charger online=0)\n"
                + "analysis: ok\n"
                + "analysis message: analysis complete\n"
                + "missing: none\n"
                + "analyzer version: 1.0.0\n"
                + "analysis timestamp: 1700000000\n"
                + "kernel release: 4.14.186\n"
                + "kernel version: Linux version 4.14.186 test\n"
                + "image sha256: aaaa\n"
                + "kernel base: 0xc0008000\n"
                + "vermagic: 4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8\n"
                + "module_layout crc: 0x0d2c15cc\n"
                + "this_module size: 0x200\n"
                + "template sha256: bbbb\n"
                + "patched sha256: cccc\n"
                + "address musb_typec_host_connect: 0xc0818fdc\n"
                + "address musb_typec_host_disconnect: 0xc08190b0\n"
                + "address _set_vbus: 0xc0818de8\n"
                + "address typec_control: 0xc16d732c\n"
                + "load status: loaded\n";
        OtgStatus k = OtgStatus.parse(koOk);
        assertTrue("ko-shim isKoShim", k.isKoShim());
        assertTrue("ko-shim analysis ok", k.isAnalysisOk());
        assertTrue("ko-shim kernel loaded", Boolean.TRUE.equals(k.kernelLoaded));
        assertEquals("ko-shim vermagic", "4.14.186 SMP preempt mod_unload modversions ARMv7 p2v8", k.vermagic);
        assertEquals("ko-shim crc", "0x0d2c15cc", k.moduleLayoutCrc);
        assertEquals("ko-shim this_module", "0x200", k.thisModuleSize);
        assertEquals("ko-shim address connect", "0xc0818fdc", k.addresses.get("musb_typec_host_connect"));
        assertEquals("ko-shim address control", "0xc16d732c", k.addresses.get("typec_control"));
        assertEquals("ko-shim patched hash", "cccc", k.patchedSha256);
        assertEquals("ko-shim image hash", "aaaa", k.imageSha256);
        assertEquals("ko-shim load", "loaded", k.loadStatus);
        assertEquals("ko-shim missing", "none", k.missing);
    }

    @Test
    public void parsesAnalysisStates() {
        OtgStatus pend = OtgStatus.parse(
                "operation: ko-shim\nanalysis: pending\nanalysis message: waiting\nmissing: unknown\n");
        assertTrue("pending busy", pend.isAnalysisPendingOrRunning());
        assertFalse("pending not ok", pend.isAnalysisOk());

        OtgStatus run = OtgStatus.parse(
                "operation: ko-shim\nanalysis: running\nanalysis message: analyzing\nmissing: none\n");
        assertTrue("running busy", run.isAnalysisPendingOrRunning());

        OtgStatus inc = OtgStatus.parse(
                "operation: ko-shim\nanalysis: incomplete\nanalysis message: typec_control pattern missing\n"
                        + "missing: typec_control, _set_vbus\n");
        assertTrue("incomplete", inc.isAnalysisIncomplete());
        assertEquals("incomplete message", "typec_control pattern missing", inc.analysisMessage);
        assertEquals("incomplete missing", "typec_control, _set_vbus", inc.missing);

        OtgStatus fail = OtgStatus.parse(
                "operation: ko-shim\nanalysis: failed\nanalysis message: module load failed: errno 8\n"
                        + "missing: none\nload status: failed (errno 8)\n");
        assertTrue("failed", fail.isAnalysisFailed());
        assertEquals("failed load status", "failed (errno 8)", fail.loadStatus);
    }

    @Test
    public void detectsLegacyAndUnknownAndNull() {
        String legacy = "state: off\n"
                + "guard: stopped\n"
                + "kernel module: loaded (action=0)\n"
                + "vbus_on: N\n"
                + "external power: 0 (power_supply/usb online=0, ac online=0, charger online=0)\n"
                + "usb devices: none\n";
        OtgStatus l = OtgStatus.parse(legacy);
        assertTrue("legacy detected", l.isLegacy());
        assertNull("legacy operation absent", l.operation);
        assertNull("legacy analysis absent", l.analysis);
        assertTrue("legacy kernel loaded", Boolean.TRUE.equals(l.kernelLoaded));

        OtgStatus unk = OtgStatus.parse(
                "operation: unknown\nanalysis: failed\n"
                        + "analysis message: ambiguous kernel backend interface\nmissing: none\n");
        assertFalse("unknown operation not legacy", unk.isLegacy());
        assertEquals("unknown operation normalized", "unknown", unk.operation);
        assertTrue("unknown analysis failed", unk.isAnalysisFailed());

        OtgStatus nul = OtgStatus.parse(null);
        assertNull("null state", nul.state);
        assertTrue("null is legacy", nul.isLegacy());
    }
}
