package com.botwithus.bot.api.input;

/**
 * What became of one key press sent with
 * {@link com.botwithus.bot.api.domain.KeyboardAPI#sendKey(int, int)} or started with
 * {@link com.botwithus.bot.api.domain.KeyboardAPI#holdKey(int, int)}.
 *
 * <p>Only {@link #SENT} means the client received the key. The three focus
 * results are refusals the agent makes before delivery or, for
 * {@link #FOCUS_LOST}, during a hold.</p>
 *
 * <p>Constants may be added as the agent learns new answers, so a {@code switch} over
 * this type should have a {@code default}.</p>
 */
public enum KeyResult {
    /**
     * The key down and key up were posted to the client's render view. From
     * {@code holdKey}: the key down was posted, and the key is down now.
     */
    SENT,
    /**
     * The agent accepted the call but could not post the whole press. The key may have been partly delivered (a key
     * down whose key up failed), so a caller must not assume the client ignored it.
     */
    NOT_SENT,
    /**
     * The client's render view does not hold the keyboard, so the client would
     * drop the key and the agent did not send it. Arm {@link FocusMode#AGENT}
     * or focus the client.
     */
    NOT_FOCUSED,
    /** The agent has no render view window to send to (the client is not up yet, or is closing). */
    NO_WINDOW,
    /** Focus left the render view during a hold, and the key was released early. */
    FOCUS_LOST,
    /**
     * A key is already held down with {@code holdKey}, by this script or by anyone else
     * on the same game, and only one key can be down at a time. Nothing was sent.
     */
    KEY_HELD
}
