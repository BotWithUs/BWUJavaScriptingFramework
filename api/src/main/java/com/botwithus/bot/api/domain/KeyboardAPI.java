package com.botwithus.bot.api.domain;

import com.botwithus.bot.api.input.FocusMode;
import com.botwithus.bot.api.input.FocusState;
import com.botwithus.bot.api.input.KeyResult;

/**
 * Real key presses posted to the client's render view, and the focus mode that
 * decides whether a background client accepts them.
 *
 * <p>A key sent here reaches the client the way a keyboard press does, so it
 * fires whatever the player has bound to that key (an action bar slot's
 * keybind, for example). It is a different mechanism from
 * {@link com.botwithus.bot.api.GameAPI#fireKeys}, which runs a component's CS2
 * key trigger and never reaches a keybind.</p>
 *
 * <h2>Focus</h2>
 * <p>The client drops keys while its render view does not hold the keyboard,
 * so the agent refuses to send one then and {@link #sendKey(int, int)} answers
 * {@link KeyResult#NOT_FOCUSED}. With {@link FocusMode#REAL} (the default) a
 * key is only delivered while the client really has focus. Arm
 * {@link FocusMode#AGENT} with {@link #setFocusMode(FocusMode)} to send keys to
 * a background client, and set {@link FocusMode#REAL} back when done.</p>
 *
 * <h2>One key at a time</h2>
 * <p>The agent serialises presses, so only one key is ever down: there are no
 * chords and no modifier combinations (Shift plus a key).</p>
 *
 * <p>A {@link #sendKey(int, int)} hold blocks <b>every</b> other call to the agent on the same client until
 * it ends, not only key presses: the connection carries one call at a time, and
 * the agent answers this one after the key is up. Actions cannot be sent during
 * a hold; they wait and go out after it. Reads from
 * {@link com.botwithus.bot.api.GameAPI#snapshot()} keep working, because they go
 * through shared memory. To act while a key is down, use
 * {@link #holdKey(int, int)}, which returns at once.</p>
 *
 * @see com.botwithus.bot.api.GameAPI
 */
public interface KeyboardAPI {

    /** Largest Win32 virtual-key code {@link #sendKey(int, int)} accepts. */
    int MAX_VIRTUAL_KEY = 255;

    /** Longest hold {@link #sendKey(int, int)} accepts, in milliseconds. */
    int MAX_HOLD_MS = 5_000;

    /**
     * Longest hold {@link #holdKey(int, int)} accepts, in milliseconds. Longer than
     * {@link #MAX_HOLD_MS} because this hold does not block other calls.
     */
    int MAX_KEY_DOWN_MS = 120_000;

    /**
     * Presses and releases one key with no hold. Same as
     * {@code sendKey(virtualKey, 0)}.
     *
     * <p>Needs the render view to hold the keyboard: the client really focused,
     * or {@link FocusMode#AGENT} armed. One key is down at a time; there are no
     * chords.</p>
     *
     * @param virtualKey Win32 virtual-key code, {@code 0} to {@link #MAX_VIRTUAL_KEY}
     * @return what became of the press; only {@link KeyResult#SENT} means it was delivered
     * @throws IllegalArgumentException if {@code virtualKey} is out of range
     */
    KeyResult sendKey(int virtualKey);

    /**
     * Presses one key, holds it for {@code holdMs}, and releases it. Blocks for
     * the hold. The agent decides from the key code whether it is an extended
     * key (arrows, navigation keys, right-hand modifiers).
     *
     * <p>Needs the render view to hold the keyboard: the client really focused,
     * or {@link FocusMode#AGENT} armed. A focus refusal is a result, not an
     * exception: {@link KeyResult#NOT_FOCUSED}, {@link KeyResult#NO_WINDOW}, or
     * {@link KeyResult#FOCUS_LOST} when focus left during the hold. One key is
     * down at a time; there are no chords.</p>
     *
     * <p>A hold blocks every other call to the agent on this client until it
     * ends, queued actions included. Snapshot reads, which use shared memory,
     * carry on meanwhile. To act while the key is down, use
     * {@link #holdKey(int, int)}. While a key is held that way, this call is refused
     * at once with {@link KeyResult#KEY_HELD}.</p>
     *
     * <p>The hold always runs to its end or until focus leaves. Stopping the script does
     * not cut it short: the script stops once this call returns. The host waits for one hold
     * of {@link #MAX_HOLD_MS} and about a second more, then takes the script's access to the
     * client away. So after a hold of several seconds return from {@code onLoop} soon, and do
     * not begin another one once a stop was requested; {@link #holdKey(int, int)} avoids the
     * wait. If the host exits during the hold, the key still stays down until the hold is
     * over.</p>
     *
     * @param virtualKey Win32 virtual-key code, {@code 0} to {@link #MAX_VIRTUAL_KEY}
     * @param holdMs     how long to hold the key down, {@code 0} to {@link #MAX_HOLD_MS}
     * @return what became of the press; only {@link KeyResult#SENT} means it was delivered
     * @throws IllegalArgumentException if {@code virtualKey} or {@code holdMs} is out of range
     */
    KeyResult sendKey(int virtualKey, int holdMs);

    /**
     * Presses one key and returns while it is still down, so the script can act during
     * the hold. The key repeats as a held key does, until {@link #releaseKey()}.
     *
     * <p>For example, cooking an inventory with Space held, so that it confirms the
     * make dialog each click on the range opens:</p>
     *
     * <pre>{@code
     * if (api.holdKey(VK_SPACE, KeyboardAPI.MAX_KEY_DOWN_MS) == KeyResult.SENT) {
     *     try {
     *         for (int i = 0; i < rawFood; i++) {
     *             api.queueAction(clickRange);
     *             Thread.sleep(1_800); // 3 ticks
     *         }
     *     } finally {
     *         api.releaseKey();
     *     }
     * }
     * }</pre>
     *
     * <p>{@code queueAction} returns once the action is queued, not once it is done, so
     * wait before releasing a key the last action still needs.</p>
     *
     * <p>The key also comes up by itself after {@code maxHoldMs}, when the render view
     * loses focus, when the connection to the agent closes, and when the script that
     * holds it stops, crashes or is revoked. Nothing announces that;
     * {@link #releaseKey()} answers {@code false} afterwards. Pausing the script does
     * <b>not</b> release it: the key stays down and repeats until {@code maxHoldMs}, so
     * release it before calling {@code ScriptContext.pause()}, and choose a
     * {@code maxHoldMs} that is acceptable if the user pauses the script.</p>
     *
     * <p>The key belongs to the script when it is held from the script's own thread or one
     * it started, from its event, message, voice and plugin-UI listeners, from
     * {@code onConfigUpdate}, or from its {@code ScriptUI}. Anywhere else the hold may be
     * recorded as the host's or as another script's, and is then not released when this
     * script stops. That goes for a shared thread pool, for a stage added to the future of
     * {@code MessageBus.request}, and for a management script's listeners on a client's
     * event bus or on the message bus. Hand the work to the script's own loop there.</p>
     *
     * <p>Needs focus as {@link #sendKey(int, int)} does, with the same refusals as
     * results. One key is down at a time on a game, whoever holds it: a second
     * {@code holdKey}, and any {@code sendKey}, answers {@link KeyResult#KEY_HELD}.
     * Release the key before switching the focus mode.</p>
     *
     * <p>An older agent has no such call and refuses it. That is thrown as the unchecked
     * exception every refused agent call raises ({@code RpcRemoteException}), not
     * returned as a {@link KeyResult}.</p>
     *
     * @param virtualKey Win32 virtual-key code, {@code 0} to {@link #MAX_VIRTUAL_KEY}
     * @param maxHoldMs  when the agent releases the key if nothing else has,
     *                   {@code 1} to {@link #MAX_KEY_DOWN_MS}
     * @return {@link KeyResult#SENT} when the key is down; any other result means there is
     *         no hold to release
     * @throws IllegalArgumentException if {@code virtualKey} or {@code maxHoldMs} is out of range
     * @throws IllegalStateException if the calling script's run has already ended, as for a
     *                               thread it left behind
     */
    KeyResult holdKey(int virtualKey, int maxHoldMs);

    /**
     * Releases the key this script holds with {@link #holdKey(int, int)}. Safe to call
     * when nothing is held. A key another script holds is left alone.
     *
     * <p>An older agent refuses this as it does {@code holdKey}.</p>
     *
     * @return {@code true} if this call ended the hold; {@code false} if this script had
     *         none, or it had already ended
     */
    boolean releaseKey();

    /**
     * Switches the client's focus mode and returns the state read back after
     * the call.
     *
     * <p>Neither failure the agent can report throws:</p>
     * <ul>
     *   <li>{@link FocusMode#AGENT} on a client where it cannot be armed returns
     *       the current state, whose {@link FocusState#available()} is
     *       {@code false}. {@link FocusMode#REAL} keeps working there.</li>
     *   <li>A switch the agent could not complete returns the state read back
     *       afterwards, which may still be the old mode. Compare its
     *       {@link FocusState#mode()} with the one asked for and retry if it
     *       differs.</li>
     * </ul>
     *
     * <p>Switching back to {@link FocusMode#REAL} needs any held key released
     * first. While a key is held with {@link #holdKey(int, int)}, the agent refuses
     * at once. During a {@link #sendKey(int, int)} hold made through this client,
     * this call waits for the hold to end like any other call; for one made through
     * another connection to the same game, the agent waits about 5.5 seconds. When
     * refused, the mode is left unchanged, the returned state says so, and the
     * caller may retry. This call presses no key and synthesises no input; key presses still
     * need focus as described on {@link #sendKey(int, int)}, one key at a time.</p>
     *
     * @param mode the mode to switch to
     * @return the state after the call
     * @throws NullPointerException if {@code mode} is {@code null}
     */
    FocusState setFocusMode(FocusMode mode);

    /**
     * The client's focus mode right now, and whether its render view really
     * holds the keyboard. A key sent while this reports {@link FocusMode#REAL}
     * with {@link FocusState#realFocusOnView()} {@code false} is refused as
     * {@link KeyResult#NOT_FOCUSED}. One key is down at a time; there are no
     * chords.
     *
     * @return the current focus state
     */
    FocusState focusMode();
}
