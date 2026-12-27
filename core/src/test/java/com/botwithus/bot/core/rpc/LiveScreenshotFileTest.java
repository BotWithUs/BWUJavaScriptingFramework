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
 * Live proof that a real {@code take_screenshot} reply, read the way the host
 * reads it, round-trips through a file into a non-blank image.
 *
 * <p>It makes the same three calls the CLI {@code screenshot} command makes
 * ({@code MapHelper.getBytes(reply, "data")}, {@code Files.write},
 * {@code ImageIO.read}), reading the image back from the <em>file</em> rather
 * than from the bytes in hand. It does not run the command; that is
 * {@code ScreenshotCommandTest}'s job, offline, in the {@code cli} module. The
 * decoded image must match the reported size and must not be blank: a sample
 * grid across it has to hold at least {@link #MIN_DISTINCT_COLOURS} distinct
 * colours, which a black, single-colour or near-flat capture does not.</p>
 *
 * <p>The file is {@code build/live-screenshots/latest.png}, overwritten on
 * every run, so it can be inspected without piling up.</p>
 *
 * <p>Disabled by default — run it with
 * {@code :core:harnessTest -PharnessTests=*LiveScreenshotFileTest*}, which sets
 * {@code botwithus.smoke.live}. Requires an injected agent.</p>
 */
class LiveScreenshotFileTest {

    private static final Logger log = LoggerFactory.getLogger(LiveScreenshotFileTest.class);

    private static final Path OUTPUT_FILE = Path.of("build", "live-screenshots", "latest.png");

    /** Samples per axis; the grid spans the whole image edge to edge. */
    private static final int SAMPLE_GRID = 16;

    /** Fewest distinct sampled colours a real game frame is accepted with. */
    private static final int MIN_DISTINCT_COLOURS = 8;

    /** Bits of a packed ARGB pixel that carry colour; alpha is not part of the comparison. */
    private static final int RGB_MASK = 0x00FF_FFFF;

    @Test
    @EnabledIfSystemProperty(named = "botwithus.smoke.live", matches = "true")
    void aRealReplyRoundTripsThroughAFileIntoANonBlankImage() throws IOException {
        ScreenshotReply reply;
        try (PipeClient pipe = new PipeClient(LiveAgent.attachOrFail().pipeName())) {
            reply = ScreenshotReply.take(new RpcClient(pipe));
        }
        log.info("{}", reply.describe());

        Path file = write(reply.png());
        assertEquals(reply.png().length, Files.size(file), "file size differs from the reply's data");

        BufferedImage image = ImageIO.read(file.toFile());
        assertNotNull(image, "ImageIO could not decode the written file " + file.toAbsolutePath());
        log.info("wrote {} ({} bytes), decoded {}x{}", file.toAbsolutePath(), Files.size(file),
                image.getWidth(), image.getHeight());
        assertEquals(reply.width(), image.getWidth(), "decoded width vs reply width");
        assertEquals(reply.height(), image.getHeight(), "decoded height vs reply height");

        int colours = distinctSampledColours(image);
        assertTrue(colours >= MIN_DISTINCT_COLOURS, "the screenshot looks blank: " + colours
                + " distinct colours across a " + SAMPLE_GRID + "x" + SAMPLE_GRID + " grid in "
                + file.toAbsolutePath());
    }

    private static Path write(byte[] png) throws IOException {
        Files.createDirectories(OUTPUT_FILE.getParent());
        Files.write(OUTPUT_FILE, png);
        return OUTPUT_FILE;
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
