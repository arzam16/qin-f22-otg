package org.qin.otg.tools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Validates a built Magisk module zip: layout, modes, timestamps, CRCs and contents. */
public final class ModuleZipValidator {
    private static final int EOCD_SIG = 0x06054b50;
    private static final int CEN_SIG = 0x02014b50;
    private static final int EXPECTED_DOS_TIME = 0;
    private static final int EXPECTED_DOS_DATE = 0x41; // 1980-02-01 00:00:00

    private static final Map<String, Integer> MODULE_FILES = new LinkedHashMap<>();
    private static final Set<String> MODULE_DIRS = new LinkedHashSet<>();
    private static final Map<String, Integer> BUNDLED_EXTRA_FILES = new LinkedHashMap<>();
    private static final Set<String> BUNDLED_EXTRA_DIRS = new LinkedHashSet<>();

    static {
        // Mode categorization: system/bin/*, bin/* and *.sh are 0755;
        // everything else is 0644.
        MODULE_FILES.put("module.prop", 0644);
        MODULE_FILES.put("service.sh", 0755);
        MODULE_FILES.put("post-fs-data.sh", 0755);
        MODULE_FILES.put("uninstall.sh", 0755);
        MODULE_FILES.put("system/bin/qin-otg", 0755);
        MODULE_FILES.put("bin/qin-otg-common.sh", 0755);
        MODULE_FILES.put("bin/qin-otg-cli.sh", 0755);
        MODULE_FILES.put("bin/qin-otg-guard.sh", 0755);
        MODULE_FILES.put("bin/qin_otg_analyzer", 0755);
        MODULE_FILES.put("qin_otg_trigger.ko.template", 0644);
        MODULE_FILES.put("META-INF/com/google/android/update-binary", 0755);
        MODULE_FILES.put("META-INF/com/google/android/updater-script", 0644);
        MODULE_DIRS.addAll(Arrays.asList(
                "bin/", "system/", "system/bin/",
                "META-INF/", "META-INF/com/", "META-INF/com/google/",
                "META-INF/com/google/android/"));

        BUNDLED_EXTRA_FILES.put("system/app/QinOtg/QinOtg.apk", 0644);
        BUNDLED_EXTRA_DIRS.addAll(Arrays.asList(
                "system/app/", "system/app/QinOtg/"));
    }

    private ModuleZipValidator() {}

    public static String validate(
            Path zipPath,
            boolean bundled,
            Path payloadStageDir,
            Path analyzerPath,
            Path apkPath) {
        if (!Files.isRegularFile(zipPath)) {
            throw new IllegalStateException("zip not found: " + zipPath);
        }
        byte[] data;
        try {
            data = Files.readAllBytes(zipPath);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read zip " + zipPath + ": " + e.getMessage(), e);
        }

        List<CentralEntry> entries = parseCentralDirectory(data, zipPath.toString());
        Map<String, CentralEntry> byName = new LinkedHashMap<>();
        for (CentralEntry e : entries) {
            if (byName.put(e.name, e) != null) {
                throw new IllegalStateException("duplicate zip entry: " + e.name);
            }
            if (e.name.startsWith("/") || e.name.contains("..") || e.name.contains("\\")) {
                throw new IllegalStateException("unsafe zip entry: " + e.name);
            }
            if (e.dosTime != EXPECTED_DOS_TIME || e.dosDate != EXPECTED_DOS_DATE) {
                throw new IllegalStateException("non-deterministic timestamp on entry " + e.name
                        + ": dosTime=0x" + Integer.toHexString(e.dosTime)
                        + " dosDate=0x" + Integer.toHexString(e.dosDate));
            }
            if ((e.versionMadeBy >> 8) != 3) {
                throw new IllegalStateException("entry " + e.name
                        + " is not Unix-created (versionMadeBy=0x"
                        + Integer.toHexString(e.versionMadeBy) + ")");
            }
        }

        Map<String, Integer> expectedFiles = new LinkedHashMap<>(MODULE_FILES);
        Set<String> expectedDirs = new LinkedHashSet<>(MODULE_DIRS);
        if (bundled) {
            expectedFiles.putAll(BUNDLED_EXTRA_FILES);
            expectedDirs.addAll(BUNDLED_EXTRA_DIRS);
        }

        for (CentralEntry e : entries) {
            if (e.name.endsWith("/")) {
                if (!expectedDirs.contains(e.name)) {
                    throw new IllegalStateException("unexpected directory entry in zip: " + e.name);
                }
                expectMode(e, 0755);
            } else {
                Integer mode = expectedFiles.get(e.name);
                if (mode == null) {
                    throw new IllegalStateException("unexpected file entry in zip: " + e.name);
                }
                expectMode(e, mode);
            }
        }
        for (String required : expectedFiles.keySet()) {
            if (!byName.containsKey(required)) {
                throw new IllegalStateException("missing entry in zip: " + required);
            }
        }
        if (!bundled) {
            for (String forbidden : BUNDLED_EXTRA_FILES.keySet()) {
                if (byName.containsKey(forbidden)) {
                    throw new IllegalStateException(
                            "module-only zip must not contain bundled app entry: " + forbidden);
                }
            }
        }

        // Verify CRCs, sizes and exact bytes against staged inputs.
        Map<String, byte[]> contents = new HashMap<>();
        try (ZipFile zf = new ZipFile(zipPath.toFile())) {
            for (CentralEntry ce : entries) {
                ZipEntry ze = zf.getEntry(ce.name);
                if (ze == null) {
                    throw new IllegalStateException("zip central directory entry missing: " + ce.name);
                }
                if (ze.getMethod() != ce.method) {
                    throw new IllegalStateException("method mismatch for " + ce.name);
                }
                try (InputStream in = zf.getInputStream(ze)) {
                    byte[] bytes = in.readAllBytes();
                    CRC32 crc = new CRC32();
                    crc.update(bytes);
                    if (bytes.length != ce.uncompressedSize) {
                        throw new IllegalStateException("size mismatch for " + ce.name
                                + ": " + bytes.length + " != " + ce.uncompressedSize);
                    }
                    if (crc.getValue() != ce.crc) {
                        throw new IllegalStateException("CRC mismatch for " + ce.name);
                    }
                    contents.put(ce.name, bytes);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("corrupt zip " + zipPath + ": " + e.getMessage(), e);
        }

        for (Map.Entry<String, Integer> expected : expectedFiles.entrySet()) {
            String rel = expected.getKey();
            byte[] actual = contents.get(rel);
            if (actual == null) {
                throw new IllegalStateException("missing file content in zip: " + rel);
            }
            Path expectedSource;
            if (rel.equals("system/app/QinOtg/QinOtg.apk")) {
                if (apkPath == null) {
                    throw new IllegalStateException("bundled APK path not provided");
                }
                expectedSource = apkPath;
            } else if (rel.equals("bin/qin_otg_analyzer")) {
                if (analyzerPath == null) {
                    throw new IllegalStateException("analyzer path not provided");
                }
                expectedSource = analyzerPath;
            } else {
                expectedSource = payloadStageDir.resolve(rel);
            }
            byte[] expectedBytes;
            try {
                expectedBytes = Files.readAllBytes(expectedSource);
            } catch (IOException e) {
                throw new IllegalStateException("cannot read expected source " + expectedSource
                        + ": " + e.getMessage(), e);
            }
            if (!Arrays.equals(actual, expectedBytes)) {
                throw new IllegalStateException("zip entry " + rel
                        + " differs from expected source " + expectedSource);
            }
        }

        byte[] moduleProp = contents.get("module.prop");
        PayloadValidator.ModuleInfo info = PayloadValidator.parseModuleProp(moduleProp);
        String analyzerInfo = ElfValidator.validateAnalyzer(contents.get("bin/qin_otg_analyzer"),
                "zip bin/qin_otg_analyzer");
        String templateInfo = ElfValidator.validateTemplate(
                contents.get("qin_otg_trigger.ko.template"), "zip template");

        String apkInfo = "";
        if (bundled) {
            byte[] apkBytes = contents.get("system/app/QinOtg/QinOtg.apk");
            if (apkPath == null) {
                throw new IllegalStateException("bundled APK path not provided");
            }
            apkInfo = "; bundled APK byte-identical to " + apkPath.getFileName()
                    + " (" + apkBytes.length + " bytes, sha256=" + ElfValidator.sha256(apkBytes) + ")";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("zip OK: ").append(entries.size()).append(" entries, ").append(data.length)
                .append(" bytes, sha256=").append(ElfValidator.sha256(data))
                .append("; module id=").append(info.id)
                .append(" version=").append(info.version)
                .append(" versionCode=").append(info.versionCode)
                .append("; analyzer: ").append(analyzerInfo)
                .append("; template: ").append(templateInfo)
                .append(apkInfo);
        return sb.toString();
    }

    private static void expectMode(CentralEntry e, int expected) {
        int actual = (int) ((e.externalAttrs >>> 16) & 0777);
        if (actual != expected) {
            throw new IllegalStateException("entry " + e.name + " mode is "
                    + String.format("%04o", actual) + ", expected "
                    + String.format("%04o", expected));
        }
    }

    private static List<CentralEntry> parseCentralDirectory(byte[] data, String label) {
        if (data.length < 22) {
            throw new IllegalStateException(label + ": not a zip file (too small)");
        }
        int eocd = -1;
        for (int i = data.length - 22; i >= Math.max(0, data.length - 22 - 65535); i--) {
            if (u32(data, i) == EOCD_SIG) {
                int commentLen = u16(data, i + 20);
                if (i + 22 + commentLen == data.length) {
                    eocd = i;
                    break;
                }
            }
        }
        if (eocd < 0) {
            throw new IllegalStateException(label + ": end of central directory not found");
        }
        int total = u16(data, eocd + 10);
        long cdSize = u32(data, eocd + 12);
        long cdOffset = u32(data, eocd + 16);
        if (cdOffset + cdSize > data.length) {
            throw new IllegalStateException(label + ": central directory out of range");
        }
        List<CentralEntry> entries = new ArrayList<>(total);
        long off = cdOffset;
        for (int i = 0; i < total; i++) {
            if (off + 46 > cdOffset + cdSize || u32(data, (int) off) != CEN_SIG) {
                throw new IllegalStateException(label + ": bad central directory header at entry " + i);
            }
            int o = (int) off;
            CentralEntry e = new CentralEntry();
            e.versionMadeBy = u16(data, o + 4);
            e.method = u16(data, o + 10);
            e.dosTime = u16(data, o + 12);
            e.dosDate = u16(data, o + 14);
            e.crc = u32(data, o + 16);
            e.compressedSize = u32(data, o + 20);
            e.uncompressedSize = u32(data, o + 24);
            int nameLen = u16(data, o + 28);
            int extraLen = u16(data, o + 30);
            int commentLen = u16(data, o + 32);
            e.externalAttrs = u32(data, o + 38);
            e.localHeaderOffset = u32(data, o + 42);
            int nameOff = o + 46;
            if (nameOff + nameLen + extraLen + commentLen > data.length) {
                throw new IllegalStateException(label + ": truncated central directory entry");
            }
            e.name = new String(data, nameOff, nameLen, StandardCharsets.UTF_8);
            entries.add(e);
            off = nameOff + nameLen + extraLen + commentLen;
        }
        return entries;
    }

    private static int u16(byte[] d, int o) {
        return (d[o] & 0xff) | ((d[o + 1] & 0xff) << 8);
    }

    private static long u32(byte[] d, int o) {
        return ((long) (d[o] & 0xff))
                | ((long) (d[o + 1] & 0xff) << 8)
                | ((long) (d[o + 2] & 0xff) << 16)
                | ((long) (d[o + 3] & 0xff) << 24);
    }

    private static final class CentralEntry {
        String name;
        int versionMadeBy;
        int method;
        int dosTime;
        int dosDate;
        long crc;
        long compressedSize;
        long uncompressedSize;
        long externalAttrs;
        long localHeaderOffset;
    }
}
