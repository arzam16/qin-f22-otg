package org.qin.otg.tools;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/** Locates the Android SDK from environment variables or local.properties. */
public final class SdkLocator {
    private SdkLocator() {}

    public static Path findSdk(Path projectRoot) {
        for (String key : new String[] {"ANDROID_SDK_ROOT", "ANDROID_HOME", "ANDROID_SDK"}) {
            String value = System.getenv(key);
            if (value != null && !value.isBlank()) {
                Path p = Paths.get(value);
                if (Files.isDirectory(p)) {
                    return p;
                }
            }
        }
        Path localProps = projectRoot.resolve("local.properties");
        if (Files.isRegularFile(localProps)) {
            Properties props = new Properties();
            try (InputStream in = Files.newInputStream(localProps)) {
                props.load(in);
            } catch (IOException e) {
                throw new IllegalStateException("cannot read " + localProps + ": " + e.getMessage(), e);
            }
            String sdkDir = props.getProperty("sdk.dir");
            if (sdkDir != null && !sdkDir.isBlank()) {
                Path p = Paths.get(sdkDir);
                if (Files.isDirectory(p)) {
                    return p;
                }
            }
        }
        throw new IllegalStateException("Android SDK not found. Set ANDROID_SDK_ROOT/"
                + "ANDROID_HOME or sdk.dir in local.properties");
    }
}
