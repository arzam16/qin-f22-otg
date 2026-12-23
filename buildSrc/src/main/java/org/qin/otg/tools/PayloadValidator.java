package org.qin.otg.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Validation of the Magisk payload source tree. */
public final class PayloadValidator {
    public static final List<String> REQUIRED_FILES = Arrays.asList(
            "module.prop",
            "service.sh",
            "post-fs-data.sh",
            "uninstall.sh",
            "system/bin/qin-otg",
            "bin/qin-otg-common.sh",
            "bin/qin-otg-cli.sh",
            "bin/qin-otg-guard.sh",
            "qin_otg_trigger.ko.template",
            "META-INF/com/google/android/update-binary",
            "META-INF/com/google/android/updater-script"
    );

    public static final List<String> SHELL_SCRIPTS = Arrays.asList(
            "service.sh",
            "post-fs-data.sh",
            "uninstall.sh",
            "bin/qin-otg-common.sh",
            "bin/qin-otg-cli.sh",
            "bin/qin-otg-guard.sh",
            "system/bin/qin-otg",
            "META-INF/com/google/android/update-binary"
    );

    private static final Pattern VERSION_PATTERN = Pattern.compile("^v[0-9]+\\.[0-9]+\\.[0-9]+.*$");
    private static final Pattern VERSION_CODE_PATTERN = Pattern.compile("^[0-9]+$");

    private PayloadValidator() {}

    public static final class ModuleInfo {
        public final String id;
        public final String version;
        public final String versionCode;

        ModuleInfo(String id, String version, String versionCode) {
            this.id = id;
            this.version = version;
            this.versionCode = versionCode;
        }
    }

    public static ModuleInfo validate(Path payloadDir) {
        if (!Files.isDirectory(payloadDir)) {
            throw new IllegalStateException("missing module payload directory: " + payloadDir);
        }
        for (String rel : REQUIRED_FILES) {
            Path p = payloadDir.resolve(rel);
            if (!Files.isRegularFile(p)) {
                throw new IllegalStateException("missing required payload file: " + p);
            }
        }
        if (Files.exists(payloadDir.resolve("bin/qin-otg-daemon.sh"))) {
            throw new IllegalStateException(
                    "obsolete bin/qin-otg-daemon.sh must not be present in payload");
        }
        if (Files.exists(payloadDir.resolve("bin/qin_otg_analyzer"))) {
            throw new IllegalStateException(
                    "prebuilt bin/qin_otg_analyzer must not be present in payload sources");
        }
        if (Files.exists(payloadDir.resolve("qin_otg_trigger.ko"))) {
            throw new IllegalStateException(
                    "legacy loadable qin_otg_trigger.ko must not be in payload");
        }

        // Scan payload files for obsolete auto-mode references and stray APKs.
        try (Stream<Path> walk = Files.walk(payloadDir)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path p : files) {
                String rel = payloadDir.relativize(p).toString().replace('\\', '/');
                if (rel.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                    throw new IllegalStateException(
                            "companion APK must not be present in module payload sources: " + rel);
                }
                String text = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                for (String banned : Arrays.asList("qin-otg-daemon", "mode=auto", "saved mode")) {
                    if (text.contains(banned)) {
                        throw new IllegalStateException(
                                "obsolete auto-mode reference '" + banned + "' found in " + rel);
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot scan payload: " + e.getMessage(), e);
        }

        // Payload shell scripts must never call insmod (analyzer loads verified copy).
        for (String rel : SHELL_SCRIPTS) {
            Path p = payloadDir.resolve(rel);
            List<String> lines;
            try {
                lines = Files.readAllLines(p, StandardCharsets.ISO_8859_1);
            } catch (IOException e) {
                throw new IllegalStateException("cannot read " + rel + ": " + e.getMessage(), e);
            }
            int lineNo = 0;
            for (String line : lines) {
                lineNo++;
                String trimmed = line.stripLeading();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                if (line.contains("insmod")) {
                    throw new IllegalStateException(
                            "payload shell script must not call insmod: " + rel + ":" + lineNo);
                }
            }
            checkShellSyntax(p);
        }

        String service;
        try {
            service = Files.readString(payloadDir.resolve("service.sh"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read service.sh: " + e.getMessage(), e);
        }
        if (!service.contains("qin_otg_trigger.ko.template")) {
            throw new IllegalStateException("service.sh missing template reference");
        }

        ModuleInfo info;
        try {
            info = parseModuleProp(Files.readAllBytes(payloadDir.resolve("module.prop")));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read module.prop: " + e.getMessage(), e);
        }
        ElfValidator.validateTemplate(payloadDir.resolve("qin_otg_trigger.ko.template"));
        return info;
    }

    public static ModuleInfo validateAndDescribe(Path payloadDir, StringBuilder detail) {
        ModuleInfo info = validate(payloadDir);
        detail.append("payload OK: id=").append(info.id)
                .append(" version=").append(info.version)
                .append(" versionCode=").append(info.versionCode)
                .append("; template: ")
                .append(ElfValidator.validateTemplate(payloadDir.resolve("qin_otg_trigger.ko.template")));
        return info;
    }

    public static ModuleInfo parseModuleProp(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        String id = null;
        String version = null;
        String versionCode = null;
        for (String raw : text.split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.startsWith("id=") && id == null) {
                id = line.substring(3);
            } else if (line.startsWith("version=") && version == null) {
                version = line.substring("version=".length());
            } else if (line.startsWith("versionCode=") && versionCode == null) {
                versionCode = line.substring("versionCode=".length());
            }
        }
        if (!"qin_otg".equals(id)) {
            throw new IllegalStateException(
                    "module.prop id is not qin_otg: '" + id + "'");
        }
        if (version == null || !VERSION_PATTERN.matcher(version).matches()) {
            throw new IllegalStateException(
                    "module.prop has invalid or missing version: '" + version + "'");
        }
        if (versionCode == null || !VERSION_CODE_PATTERN.matcher(versionCode).matches()) {
            throw new IllegalStateException(
                    "module.prop has invalid or missing versionCode: '" + versionCode + "'");
        }
        return new ModuleInfo(id, version, versionCode);
    }

    private static void checkShellSyntax(Path script) {
        try {
            ProcessBuilder pb = new ProcessBuilder("sh", "-n", script.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] output = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            if (rc != 0) {
                throw new IllegalStateException("shell syntax check failed for "
                        + script.getFileName() + ": " + new String(output, StandardCharsets.UTF_8).trim());
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot run sh -n for " + script + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while checking " + script, e);
        }
    }
}
