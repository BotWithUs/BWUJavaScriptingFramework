package com.botwithus.bot.cli.command.impl;

import com.botwithus.bot.cli.CliContext;
import com.botwithus.bot.cli.FakeAgent;
import com.botwithus.bot.cli.TestContexts;
import com.botwithus.bot.cli.command.CommandParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link ScreenshotCommand#execute} offline, over a {@link FakeAgent}
 * whose {@code take_screenshot} answers the agent's reply shapes, and checks
 * what lands on disk and what the user is told. Every file it writes is under
 * the test's own temp dir.
 */
class ScreenshotCommandTest {

    private static final String TAKE_SCREENSHOT = "take_screenshot";
    private static final String CLIENT = "BotWithUs_1";
    private static final String SCREENSHOT = "screenshot";
    private static final String ESCAPING_NAME = "x.png";
    private static final int IMAGE_WIDTH = 4;
    private static final int IMAGE_HEIGHT = 3;
    private static final int RED = 0xFF0000;
    private static final int BLUE = 0x0000FF;

    @TempDir
    Path dir;

    @Test
    void execute_pngReply_writesTheReplyBytesToAFileThatDecodes() throws IOException {
        byte[] png = twoColourPng();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Path screenshots = run(SCREENSHOT, successReply(png), out);

        List<Path> written = filesIn(screenshots);
        assertEquals(1, written.size(), "one file per screenshot; got " + written);
        Path file = written.getFirst();
        assertArrayEquals(png, Files.readAllBytes(file), "the file holds exactly the reply's data");
        BufferedImage image = ImageIO.read(file.toFile());
        assertNotNull(image, "the written file does not decode");
        assertEquals(IMAGE_WIDTH, image.getWidth());
        assertEquals(IMAGE_HEIGHT, image.getHeight());
        assertTrue(text(out).contains("Saved: " + file.toAbsolutePath()), text(out));
    }

    @Test
    void execute_errorReply_printsTheErrorCodeAndWritesNothing() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Path screenshots = run(SCREENSHOT, Map.of("error", "minimized"), out);

        assertTrue(text(out).contains("minimized"), "the agent's error code is shown: " + text(out));
        assertFalse(text(out).contains("Saved:"), text(out));
        assertTrue(filesIn(screenshots).isEmpty(), "nothing is written on an error reply");
    }

    @Test
    void execute_nameEscapingTheScreenshotsDir_isRefusedAndWritesNothing() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Path screenshots = run(SCREENSHOT + " ../" + ESCAPING_NAME, successReply(twoColourPng()), out);

        assertTrue(text(out).contains("Invalid path"), "the escape is refused: " + text(out));
        assertFalse(Files.exists(screenshots.resolveSibling(ESCAPING_NAME)), "nothing written outside the dir");
        assertTrue(filesIn(screenshots).isEmpty(), "nothing written inside it either");
    }

    /** Runs {@code commandLine} against an agent answering {@code reply}; returns the screenshots dir. */
    private Path run(String commandLine, Map<String, Object> reply, ByteArrayOutputStream out) {
        CliContext ctx = TestContexts.inDirInLine(dir, new PrintStream(out, true, StandardCharsets.UTF_8));
        TestContexts.register(ctx, new FakeAgent().reply(TAKE_SCREENSHOT, reply).connection(CLIENT));
        Path screenshots = dir.resolve("screenshots");
        new ScreenshotCommand(screenshots).execute(CommandParser.parse(commandLine), ctx);
        return screenshots;
    }

    private static Map<String, Object> successReply(byte[] png) {
        return Map.of("data", png, "format", "png",
                "width", IMAGE_WIDTH, "height", IMAGE_HEIGHT,
                "source_width", IMAGE_WIDTH, "source_height", IMAGE_HEIGHT);
    }

    /** A small real PNG: left half red, right half blue. */
    private static byte[] twoColourPng() throws IOException {
        BufferedImage image = new BufferedImage(IMAGE_WIDTH, IMAGE_HEIGHT, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < IMAGE_HEIGHT; y++) {
            for (int x = 0; x < IMAGE_WIDTH; x++) {
                image.setRGB(x, y, x < IMAGE_WIDTH / 2 ? RED : BLUE);
            }
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", png), "no PNG writer");
        return png.toByteArray();
    }

    private static List<Path> filesIn(Path screenshots) throws IOException {
        if (!Files.isDirectory(screenshots)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(screenshots)) {
            return files.toList();
        }
    }

    private static String text(ByteArrayOutputStream out) {
        return out.toString(StandardCharsets.UTF_8);
    }
}
