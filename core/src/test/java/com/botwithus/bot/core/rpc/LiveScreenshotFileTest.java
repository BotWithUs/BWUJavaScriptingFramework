package com.botwithus.bot.core.rpc;

import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.test.LiveAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live proof that the host turns a {@code take_screenshot} reply into a PNG
 * file that opens.
 *
 * <p>It follows the CLI {@code screenshot} command's path step by step:
 * {@code MapHelper.getBytes(reply, "data")}, then {@code Files.write}, then
 * {@code ImageIO.read} from the <em>file</em> rather than from the bytes in
 * hand, so a write that truncated or mangled them would fail here. The decoded
 * image must match the reported size and must not be blank: a sample grid
 * across it has to hold more than one distinct colour, which a black or
 * single-colour capture does not.</p>
 *
 * <p>The file is kept under {@code build/live-screenshots/} for inspection.</p>
 *
 * <p>Disabled by default — opt in with {@code -Dbotwithus.smoke.live=true}
 * ({@code :core:harnessTest} sets it). Requires an injected agent.</p>
 */
class LiveScreenshotFileTest {

    private static final Logger log = LoggerFactory.getLogger(LiveScreenshotFileTest.class);

    private static final Path OUTPUT_DIR = Path.of("build", "live-screenshots");

    /** Samples per axis; the grid spans the whole image edge to edge. */
    private static final int SAMPLE_GRID = 16;

    /** Bits of a packed ARGB pixel that carry colour; alpha is not part of the comparison. */
    private static final int RGB_MASK = 0x00FF_FFFF;

    @Test
    @EnabledIfSystemProperty(named = "botwithus.smoke.live", matches = "true")
    void aScreenshotIsWrittenToAFileThatDecodesToANonBlankImage() throws IOException {
        ScreenshotReply reply;
        try (PipeClient pipe = new PipeClient(LiveAgent.attachOrFail().pipeName())) {
            reply = ScreenshotReply.take(new RpcClient(pipe));
        }
        log.info("{}", reply.describe());

        Path file = writeLikeTheCli(reply.png());
        BufferedImage image = ImageIO.read(file.toFile());
        assertNotNull(image, "ImageIO could not decode the written file " + file.toAbsolutePath());
        log.info("wrote {} ({} bytes), decoded {}x{}", file.toAbsolutePath(), Files.size(file),
                image.getWidth(), image.getHeight());

        assertEquals(reply.png().length, Files.size(file), "file size differs from the reply's data");
        assertEquals(reply.width(), image.getWidth(), "decoded width vs reply width");
        assertEquals(reply.height(), image.getHeight(), "decoded height vs reply height");

        int colours = distinctSampledColours(image);
        assertTrue(colours > 1, "the screenshot is blank: one colour across a "
                + SAMPLE_GRID + "x" + SAMPLE_GRID + " grid in " + file.toAbsolutePath());
    }

    private static Path writeLikeTheCli(byte[] png) throws IOException {
        Files.createDirectories(OUTPUT_DIR);
        Path file = OUTPUT_DIR.resolve("take_screenshot_" + System.currentTimeMillis() + ".png");
        Files.write(file, png);
        return file;
    }

    private static int distinctSampledColours(BufferedImage image) {
        Set<Integer> colours = new HashSet<>();
        int lastX = image.getWidth() - 1;
        int lastY = image.getHeight() - 1;
        for (int row = 0; row < SAMPLE_GRID; row++) {
            int y = lastY * row / (SAMPLE_GRID - 1);
            for (int col = 0; col < SAMPLE_GRID; col++) {
                int x = lastX * col / (SAMPLE_GRID - 1);
                colours.add(image.getRGB(x, y) & RGB_MASK);
            }
        }
        return colours.size();
    }
}
