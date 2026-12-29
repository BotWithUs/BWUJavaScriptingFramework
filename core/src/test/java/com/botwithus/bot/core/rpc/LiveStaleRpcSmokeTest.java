package com.botwithus.bot.core.rpc;

import com.botwithus.bot.core.impl.MapHelper;
import com.botwithus.bot.core.pipe.PipeClient;
import com.botwithus.bot.core.test.LiveAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live smoke test for the RPC handlers added in the stale-RPC fix.
 *
 * <p>Opens the agent {@link LiveAgent} selects and exercises
 * the five handlers that were previously stale on the C++ side:
 * {@code get_account_info}, {@code get_current_world},
 * {@code take_screenshot}, {@code start_stream}, {@code stop_stream}.
 * {@code take_screenshot} now answers a PNG; the two stream methods are
 * still stubs.</p>
 *
 * <p>Disabled by default — run it with {@code :core:liveSmokeTest}, which sets
 * {@code botwithus.smoke.live}.
 * Requires the rebuilt NXTLibrary DLL injected into a running game client.</p>
 */
class LiveStaleRpcSmokeTest {

    private static final Logger log = LoggerFactory.getLogger(LiveStaleRpcSmokeTest.class);

    private static final int GAME_STATE_IN_GAME = 30;
    private static final String NOT_IMPLEMENTED = "not_implemented";

    @Test
    @EnabledIfSystemProperty(named = "botwithus.smoke.live", matches = "true")
    void exercisesNewlyRegisteredHandlers() throws IOException {
        try (PipeClient pipe = new PipeClient(LiveAgent.attachOrFail().pipeName())) {
            RpcClient rpc = new RpcClient(pipe);

            Map<String, Object> methods = rpc.callSync("rpc.list_methods", Map.of());
            log.info("rpc.list_methods returned {} keys (sanity check)", methods.size());

            Map<String, Object> ai = rpc.callSync("get_account_info", Map.of());
            log.info("get_account_info: {}", ai);
            assertNotNull(ai.get("display_name"), "display_name key must be present");
            assertNotNull(ai.get("jx_display_name"), "jx_display_name key must be present");
            assertInstanceOf(Boolean.class, ai.get("logged_in"), "logged_in must be a Boolean");
            assertInstanceOf(Boolean.class, ai.get("is_member"), "is_member must be a Boolean");

            Map<String, Object> cw = rpc.callSync("get_current_world", Map.of());
            log.info("get_current_world: {}", cw);
            assertNotNull(cw.get("world_id"), "world_id key must be present");
            int worldId = MapHelper.getInt(cw, "world_id");
            boolean loggedIn = MapHelper.getBool(ai, "logged_in");
            if (loggedIn) {
                assertTrue(worldId > 0, "logged_in but world_id=" + worldId);
            }

            assertScreenshotDecodes(rpc);

            Map<String, Object> startResp = rpc.callSync("start_stream", Map.of());
            log.info("start_stream: {}", startResp);
            assertEquals(NOT_IMPLEMENTED, startResp.get("error"),
                    "stub must respond with error=not_implemented");

            Map<String, Object> stopResp = rpc.callSync("stop_stream", Map.of());
            log.info("stop_stream: {}", stopResp);
            assertTrue(stopResp.isEmpty(),
                    "stop_stream should return an empty success map; got " + stopResp);

            // Sanity-tie back to game state — if logged_in, the LocalPlayer
            // snapshot block should agree with what get_account_info reported.
            Map<String, Object> ls = rpc.callSync("get_login_state", Map.of());
            int gameState = MapHelper.getInt(ls, "state");
            if (gameState == GAME_STATE_IN_GAME) {
                assertEquals(Boolean.TRUE, ai.get("logged_in"),
                        "get_login_state reports in-game but get_account_info says not logged in");
                assertTrue(!MapHelper.getString(ai, "display_name").isEmpty(),
                        "in-game -> non-empty display_name");
            }
        }
    }

    /**
     * {@code take_screenshot} answers a real PNG now, no longer the stub's
     * {@code not_implemented}: the reply's shape is checked by
     * {@link ScreenshotReply}, and the bytes must decode to the size it reports.
     */
    private static void assertScreenshotDecodes(RpcClient rpc) throws IOException {
        ScreenshotReply reply = ScreenshotReply.take(rpc);
        log.info("{}", reply.describe());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(reply.png()));
        assertNotNull(image, "ImageIO could not decode the take_screenshot data");
        assertEquals(reply.width(), image.getWidth(), "decoded width vs reply width");
        assertEquals(reply.height(), image.getHeight(), "decoded height vs reply height");
    }
}
