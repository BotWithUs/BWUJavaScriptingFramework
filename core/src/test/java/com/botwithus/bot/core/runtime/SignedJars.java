package com.botwithus.bot.core.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Signs a JAR with a throwaway key and then breaks the signature. */
final class SignedJars {

    private static final String PASSWORD = "changeit";
    private static final String ALIAS = "test";
    private static final byte[] OTHER_MANIFEST = "Manifest-Version: 1.0\r\nBuilt-By: another tool\r\n\r\n"
            .getBytes(StandardCharsets.UTF_8);

    private SignedJars() {}

    /** As a build that merges a signed library into the script's JAR leaves it: signature files of another manifest. */
    static void signThenReplaceManifest(Path jar, Path work) throws IOException, InterruptedException {
        sign(jar, work);
        rewrite(jar, JarFile.MANIFEST_NAME, manifest -> OTHER_MANIFEST);
    }

    /** The class {@code entry} no longer matches its digest. */
    static void signThenChangeClass(Path jar, Path work, String entry) throws IOException, InterruptedException {
        sign(jar, work);
        rewrite(jar, entry, bytes -> {
            bytes[bytes.length - 1] ^= 1;
            return bytes;
        });
    }

    private static void sign(Path jar, Path work) throws IOException, InterruptedException {
        Path keys = Files.createDirectories(work).resolve("keys.p12");
        if (!Files.exists(keys)) {
            run("keytool", "-genkeypair", "-keystore", keys.toString(), "-storepass", PASSWORD, "-alias", ALIAS,
                    "-keyalg", "EC", "-dname", "CN=test");
        }
        run("jarsigner", "-keystore", keys.toString(), "-storepass", PASSWORD, jar.toString(), ALIAS);
    }

    private static void run(String tool, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(
                List.of(Path.of(System.getProperty("java.home"), "bin", tool).toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), said);
    }

    private static void rewrite(Path jar, String entry, UnaryOperator<byte[]> change) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (ZipEntry file : Collections.list(zip.entries())) {
                files.put(file.getName(), zip.getInputStream(file).readAllBytes());
            }
        }
        files.computeIfPresent(entry, (name, bytes) -> change.apply(bytes));
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, byte[]> file : files.entrySet()) {
                out.putNextEntry(new JarEntry(file.getKey()));
                out.write(file.getValue());
                out.closeEntry();
            }
        }
    }
}
