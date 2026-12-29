package com.botwithus.bot.core.util;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Finds out why a library that is on disk does not load, and says so in words a user can
 * act on. The JVM reports only that it could not open the file, whatever the cause.
 *
 * <p>It decides from the file itself first: its length, its headers and the checksum
 * beside it. Only a file that looks whole is given to the operating system, whose answer
 * is read as an error number and never as text, which is in the user's own language.</p>
 */
public final class LibraryFault {

    private static final String DOWNLOAD_AGAIN = " Delete it, start the BotWithUs launcher so that it "
            + "downloads the file again, then restart the host.";
    private static final String INSTALL_RUNTIME = " Install the Microsoft Visual C++ Redistributable (x64) "
            + "from Microsoft's website, then restart the host.";
    /** For a runtime library that is too old: the copy beside the host's Java is used before any installed one. */
    private static final String UPDATE = " Start the BotWithUs launcher and let it update, then restart the host. "
            + "If it still fails, send this message to BotWithUs support.";
    private static final String ALLOW = " Allow the file there, then restart the host.";

    /** The Visual C++ runtime's libraries start with one of these, in lower case. */
    private static final List<String> RUNTIME_PREFIXES = List.of("msvcp140", "vcruntime140", "concrt140");

    /** Windows error numbers ({@code winerror.h}). */
    private static final int ACCESS_DENIED = 5;
    private static final int MODULE_NOT_FOUND = 126;
    private static final int PROCEDURE_NOT_FOUND = 127;
    private static final int BAD_IMAGE = 193;
    private static final int VIRUS_INFECTED = 225;
    private static final int VIRUS_DELETED = 226;
    private static final int INVALID_IMAGE_HASH = 577;
    private static final int INITIALISATION_FAILED = 1114;
    private static final int BLOCKED_BY_POLICY = 1260;
    private static final int BLOCKED_BY_CODE_INTEGRITY = 4551;

    /** The property naming the character set in which Java passes a path on to Windows. */
    private static final String PATH_CHARSET_PROPERTY = "sun.jnu.encoding";

    private final LibraryProbe probe;
    private final Charset pathCharset;

    /**
     * @param probe       asks the operating system
     * @param pathCharset the character set in which Java passes a path on to it
     */
    LibraryFault(LibraryProbe probe, Charset pathCharset) {
        this.probe = probe;
        this.pathCharset = pathCharset;
    }

    /** One that asks this machine's operating system. */
    public static LibraryFault forThisSystem() {
        return new LibraryFault(LibraryProbe.forThisSystem(),
                Charset.forName(System.getProperty(PATH_CHARSET_PROPERTY), Charset.defaultCharset()));
    }

    /**
     * Why {@code library}, which exists and did not load, cannot be used, and what to do
     * about it: whole sentences whose subject is the file, which the caller names.
     */
    public String explain(Path library) {
        byte[] file;
        try {
            file = Files.readAllBytes(library);
        } catch (IOException e) {
            return "it cannot be read (" + e + "). Antivirus may be holding it." + ALLOW;
        }
        return explain(library, file);
    }

    /** As {@link #explain(Path)}, with the bytes {@code library} holds already read. */
    String explain(Path library, byte[] file) {
        return damage(file).orElseGet(() -> refusal(library, file) + checksumNote(library, file));
    }

    /** What the file's own bytes show to be wrong, before anything tries to load it. */
    private static Optional<String> damage(byte[] file) {
        if (file.length == 0) {
            return Optional.of("the file is empty (0 bytes)." + DOWNLOAD_AGAIN);
        }
        Optional<PeImage> image = PeImage.parse(file);
        if (image.isEmpty()) {
            return Optional.of("the file is damaged: it is not a Windows library." + DOWNLOAD_AGAIN);
        }
        if (image.get().minimumBytes() > file.length) {
            return Optional.of("the file is incomplete: it has " + file.length + " bytes and should have at least "
                    + image.get().minimumBytes() + ", as after a download that was cut off." + DOWNLOAD_AGAIN);
        }
        if (image.get().machine() != PeImage.MACHINE_X64) {
            return Optional.of("the file is built for " + machineName(image.get().machine())
                    + ", and this host needs the 64-bit (x64) one." + DOWNLOAD_AGAIN);
        }
        return Optional.empty();
    }

    private static String machineName(int machine) {
        return switch (machine) {
            case PeImage.MACHINE_X86 -> "32-bit (x86)";
            case PeImage.MACHINE_ARM64 -> "ARM64";
            default -> "another processor (0x" + Integer.toHexString(machine) + ")";
        };
    }

    private String refusal(Path library, byte[] file) {
        int error = probe.errorLoading(library.toString());
        return switch (error) {
            case LibraryProbe.NO_ANSWER -> "the file looks whole, but it loads only on Windows.";
            case LibraryProbe.LOADED -> loadedThisTime(library);
            case MODULE_NOT_FOUND -> missingLibraries(file);
            case PROCEDURE_NOT_FOUND -> "a library it needs is there but is too old (Windows error 127)."
                    + UPDATE;
            case ACCESS_DENIED -> "Windows denied access to it (error 5). Its permissions or antivirus may "
                    + "be the cause." + ALLOW;
            case BAD_IMAGE -> "Windows says the file, or a library it needs, is damaged (error 193)." + DOWNLOAD_AGAIN;
            case VIRUS_INFECTED, VIRUS_DELETED -> "antivirus blocked it (Windows error " + error + ")." + ALLOW;
            case INVALID_IMAGE_HASH, BLOCKED_BY_POLICY, BLOCKED_BY_CODE_INTEGRITY ->
                    "a Windows security setting, such as Smart App Control, blocked it (error " + error + ")."
                            + ALLOW;
            case INITIALISATION_FAILED -> "it was found but failed to start (Windows error 1114)." + UPDATE;
            default -> "Windows refused to load it (error " + error + ")." + DOWNLOAD_AGAIN;
        };
    }

    /** Windows takes any name, and Java only those its character set for paths has. Otherwise the cause has passed. */
    private String loadedThisTime(Path library) {
        if (pathCharset.newEncoder().canEncode(library.toString())) {
            return "it did not load at first but did when tried again, so whatever stopped it has passed. "
                    + "Restart the host.";
        }
        return "the file is fine, but its path has characters that Java cannot pass to Windows here. Use a "
                + "folder whose name has only plain English letters, then restart the host.";
    }

    private String missingLibraries(byte[] file) {
        Predicate<String> isMissing = name -> probe.errorLoading(name) != LibraryProbe.LOADED;
        List<String> missing = PeImage.imports(file).stream().filter(isMissing).toList();
        if (missing.isEmpty()) {
            return "a library it needs is missing from this PC (Windows error 126)." + INSTALL_RUNTIME;
        }
        String names = "it needs " + String.join(", ", missing) + ", which Windows could not find or load on this PC.";
        boolean isRuntimeMissing = missing.stream().map(name -> name.toLowerCase(Locale.ROOT))
                .anyMatch(name -> RUNTIME_PREFIXES.stream().anyMatch(name::startsWith));
        return names + (isRuntimeMissing ? INSTALL_RUNTIME : DOWNLOAD_AGAIN);
    }

    /** Added to another reason, since the checksum file can itself be out of date; empty when it matches. */
    private static String checksumNote(Path library, byte[] file) {
        Path sidecar = library.resolveSibling(library.getFileName() + NativeCache.SHA256_SIDECAR_SUFFIX);
        if (!Files.isRegularFile(sidecar)) {
            return "";
        }
        try {
            String expected = Stream.of(Files.readString(sidecar).trim().split("\\s+")).findFirst().orElse("");
            String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file));
            return expected.equalsIgnoreCase(actual) ? ""
                    : " The file also does not match its checksum, so it may be damaged: if that does not help, "
                            + "delete it and let the launcher download it again.";
        } catch (IOException e) {
            return "";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e); // mandatory in every JRE
        }
    }
}
