package com.botwithus.bot.core.rpc;

import com.botwithus.bot.core.impl.MapHelper;

import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The success reply of {@code take_screenshot}, checked against its contract
 * as it is read: {@code data} is a msgpack bin that surfaces as {@code byte[]}
 * and starts with the PNG signature, {@code format} is {@code "png"}, and the
 * reported dimensions are positive.
 *
 * <p>Shared by the live tests so the shape is written down once.</p>
 */
record ScreenshotReply(byte[] png, String format, int width, int height,
                       int sourceWidth, int sourceHeight) {

    static final String METHOD = "take_screenshot";
    static final String FORMAT_PNG = "png";

    /** The eight bytes every PNG file starts with. */
    private static final byte[] PNG_SIGNATURE = {
        (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'
    };

    /** Calls the method and asserts the success shape; fails with the agent's error otherwise. */
    static ScreenshotReply take(RpcClient rpc) {
        Map<String, Object> reply = rpc.callSync(METHOD, Map.of());
        assertNotNull(reply, METHOD + " returned no result");
        byte[] png = MapHelper.getBytes(reply, "data");
        assertNotNull(png, METHOD + " carried no byte[] data; error=" + reply.get("error")
                + ", keys=" + reply.keySet());
        ScreenshotReply parsed = new ScreenshotReply(png,
                MapHelper.getString(reply, "format"),
                MapHelper.getInt(reply, "width"),
                MapHelper.getInt(reply, "height"),
                MapHelper.getInt(reply, "source_width"),
                MapHelper.getInt(reply, "source_height"));
        parsed.assertContract();
        return parsed;
    }

    /** The reply with its image bytes summarised, safe to log. */
    String describe() {
        return METHOD + "{bytes=" + png.length + ", format=" + format + ", " + width + "x" + height
                + ", source=" + sourceWidth + "x" + sourceHeight + "}";
    }

    private void assertContract() {
        assertTrue(png.length > PNG_SIGNATURE.length, "data is too short to be a PNG: " + png.length);
        assertArrayEquals(PNG_SIGNATURE, Arrays.copyOf(png, PNG_SIGNATURE.length),
                "data does not start with the PNG signature");
        assertEquals(FORMAT_PNG, format, "format");
        assertTrue(width > 0 && height > 0, "encoded size must be positive: " + width + "x" + height);
        assertTrue(sourceWidth >= width && sourceHeight >= height,
                "the encoded image is never larger than the captured client area: " + describe());
    }
}
