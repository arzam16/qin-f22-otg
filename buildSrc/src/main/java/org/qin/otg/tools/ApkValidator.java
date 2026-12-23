package org.qin.otg.tools;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Validates the release APK with aapt2 and apksigner (badging, permissions, signature). */
public final class ApkValidator {
    public static final String EXPECTED_PACKAGE = "org.qin.f22.otg";
    public static final String EXPECTED_VERSION_NAME = "1.0";
    public static final String EXPECTED_VERSION_CODE = "1";
    public static final int EXPECTED_MIN_SDK = 26;
    public static final int EXPECTED_TARGET_SDK = 30;
    public static final String EXPECTED_CERT_SHA256 =
            "8e4fcac98912da7020221c97808814ba8b96fb9c14fca455aac7088f9430c6cf";

    private static final Pattern PACKAGE_LINE = Pattern.compile(
            "^package: name='([^']*)' versionCode='([^']*)' versionName='([^']*)'");
    private static final Pattern MIN_SDK = Pattern.compile("^minSdkVersion:'([0-9]+)'");
    private static final Pattern TARGET_SDK = Pattern.compile("^targetSdkVersion:'([0-9]+)'");
    private static final Pattern CERT_SHA = Pattern.compile(
            "certificate SHA-256 digest: ([0-9a-fA-F]{64})");

    private ApkValidator() {}

    public static String validate(Path apk, Path sdkRoot) {
        if (!Files.isRegularFile(apk)) {
            throw new IllegalStateException("APK not found: " + apk);
        }
        Path buildTools = findBuildTools(sdkRoot);
        Path aapt2 = buildTools.resolve("aapt2");
        Path apksigner = buildTools.resolve("apksigner");

        ProcessResult badging = run(aapt2.toString(), "dump", "badging", apk.toString());
        if (badging.exitCode != 0) {
            throw new IllegalStateException("aapt2 dump badging failed (rc=" + badging.exitCode
                    + "): " + badging.output);
        }
        String pkgName = null;
        String versionCode = null;
        String versionName = null;
        Integer minSdk = null;
        Integer targetSdk = null;
        List<String> permissions = new ArrayList<>();
        for (String line : badging.output.split("\n")) {
            Matcher m = PACKAGE_LINE.matcher(line);
            if (m.find()) {
                pkgName = m.group(1);
                versionCode = m.group(2);
                versionName = m.group(3);
                continue;
            }
            m = MIN_SDK.matcher(line);
            if (m.find()) {
                minSdk = Integer.parseInt(m.group(1));
                continue;
            }
            m = TARGET_SDK.matcher(line);
            if (m.find()) {
                targetSdk = Integer.parseInt(m.group(1));
                continue;
            }
            if (line.startsWith("uses-permission:") || line.startsWith("uses-permission-sdk-")) {
                permissions.add(line);
            }
        }
        require(EXPECTED_PACKAGE.equals(pkgName), "APK package name '" + pkgName
                + "' != '" + EXPECTED_PACKAGE + "'");
        require(EXPECTED_VERSION_CODE.equals(versionCode), "APK versionCode '" + versionCode
                + "' != '" + EXPECTED_VERSION_CODE + "'");
        require(EXPECTED_VERSION_NAME.equals(versionName), "APK versionName '" + versionName
                + "' != '" + EXPECTED_VERSION_NAME + "'");
        require(minSdk != null && minSdk == EXPECTED_MIN_SDK, "APK minSdk '" + minSdk
                + "' != " + EXPECTED_MIN_SDK);
        require(targetSdk != null && targetSdk == EXPECTED_TARGET_SDK, "APK targetSdk '" + targetSdk
                + "' != " + EXPECTED_TARGET_SDK);
        require(permissions.isEmpty(),
                "APK declares unexpected permissions: " + String.join("; ", permissions));

        ProcessResult certs = run(apksigner.toString(), "verify", "--verbose", "--print-certs", apk.toString());
        if (certs.exitCode != 0) {
            throw new IllegalStateException("apksigner verify failed (rc=" + certs.exitCode
                    + "): " + certs.output);
        }
        String certSha = null;
        for (String line : certs.output.split("\n")) {
            Matcher m = CERT_SHA.matcher(line);
            if (m.find() && certSha == null) {
                certSha = m.group(1).toLowerCase(Locale.ROOT);
            }
        }
        require(certSha != null, "could not parse signer certificate SHA-256 from apksigner");
        require(EXPECTED_CERT_SHA256.equals(certSha),
                "APK signer cert SHA-256 '" + certSha + "' != expected update-compatible '"
                        + EXPECTED_CERT_SHA256 + "'");

        return "APK OK: package=" + pkgName + " versionCode=" + versionCode
                + " versionName=" + versionName + " minSdk=" + minSdk
                + " targetSdk=" + targetSdk + " permissions=none certSha256=" + certSha
                + " size=" + fileSize(apk) + " sha256=" + ElfValidator.sha256(apk);
    }

    private static Path findBuildTools(Path sdkRoot) {
        if (sdkRoot == null || !Files.isDirectory(sdkRoot)) {
            throw new IllegalStateException("Android SDK not found: " + sdkRoot);
        }
        Path root = sdkRoot.resolve("build-tools");
        if (!Files.isDirectory(root)) {
            throw new IllegalStateException("Android SDK build-tools directory not found: " + root);
        }
        List<Path> candidates = new ArrayList<>();
        try (Stream<Path> list = Files.list(root)) {
            list.filter(Files::isDirectory)
                    .filter(d -> Files.isExecutable(d.resolve("aapt2"))
                            && Files.isExecutable(d.resolve("apksigner")))
                    .forEach(candidates::add);
        } catch (IOException e) {
            throw new IllegalStateException("cannot list build-tools: " + e.getMessage(), e);
        }
        if (candidates.isEmpty()) {
            throw new IllegalStateException("no usable Android build-tools (aapt2/apksigner) in " + root);
        }
        candidates.sort(Comparator.comparing((Path p) -> p.getFileName().toString(),
                ApkValidator::compareVersions).reversed());
        return candidates.get(0);
    }

    private static int compareVersions(String a, String b) {
        String[] pa = a.split("[^0-9]+");
        String[] pb = b.split("[^0-9]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length && !pa[i].isEmpty() ? Integer.parseInt(pa[i]) : 0;
            int vb = i < pb.length && !pb[i].isEmpty() ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return a.compareTo(b);
    }

    private static ProcessResult run(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            String javaHome = System.getProperty("java.home");
            if (javaHome != null && !javaHome.isEmpty()) {
                pb.environment().put("JAVA_HOME", javaHome);
                String path = pb.environment().get("PATH");
                pb.environment().put("PATH", new File(javaHome, "bin").getAbsolutePath()
                        + (path != null ? File.pathSeparator + path : ""));
            }
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            int rc = p.waitFor();
            return new ProcessResult(rc, new String(out, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("failed to run " + String.join(" ", cmd) + ": "
                    + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted running " + String.join(" ", cmd), e);
        }
    }

    private static long fileSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void require(boolean cond, String msg) {
        if (!cond) {
            throw new IllegalStateException("APK validation failed: " + msg);
        }
    }

    private static final class ProcessResult {
        final int exitCode;
        final String output;

        ProcessResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}
