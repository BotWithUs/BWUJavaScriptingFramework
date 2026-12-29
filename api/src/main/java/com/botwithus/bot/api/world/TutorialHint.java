package com.botwithus.bot.api.world;

import com.botwithus.bot.api.GameAPI;
import com.botwithus.bot.api.gameval.GamevalRef;
import com.botwithus.bot.api.gameval.GamevalType;
import com.botwithus.bot.api.inventory.ActionTypes;
import com.botwithus.bot.api.model.Component;
import com.botwithus.bot.api.model.GameAction;
import com.botwithus.bot.api.util.Interfaces;
import com.botwithus.bot.api.util.Timing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Closes the game's tutorial hint before the minimap's home-teleport button is clicked.
 *
 * <p>With a hint showing, the game has been seen to ignore that click, so the lodestone
 * network never opens. The hint's own Close button is used, and only when it is on screen: the
 * hint interface being open does not by itself mean that a hint is showing. Nothing else in the
 * hint is clicked, and a hint that cannot be closed never stops the home click.</p>
 */
public final class TutorialHint {

    /** Longest wait for the hint to go after its Close is clicked, in ms. */
    public static final long CLOSE_TIMEOUT_MS = 3_000L;

    /** Blocks until a condition holds, for a limited time. */
    @FunctionalInterface
    public interface Wait {

        /** Returns true when {@code condition} held, false when time ran out or the caller was stopped. */
        boolean until(BooleanSupplier condition, long timeoutMs);
    }

    private static final Logger log = LoggerFactory.getLogger(TutorialHint.class);

    private static final int HINT_INTERFACE = 955;
    private static final GamevalRef HINT_WINDOW = new GamevalRef(GamevalType.INTERFACE,
            "UITUTORIAL", HINT_INTERFACE);
    private static final GamevalRef CLOSE_BUTTON = new GamevalRef(GamevalType.COMPONENT,
            "UITUTORIAL__CLOSE", Interfaces.componentHash(HINT_INTERFACE, 20));
    /** Only read, as a sign that a hint is showing. It is never clicked. */
    private static final GamevalRef CONTINUE_BUTTON = new GamevalRef(GamevalType.COMPONENT,
            "UITUTORIAL__OK_BUTTON", Interfaces.componentHash(HINT_INTERFACE, 17));
    private static final String CLOSE_OPTION = "Close";
    private static final int NO_SUB_INDEX = -1;

    private static final String NOT_CLOSABLE = "a tutorial hint is showing and offers no Close";
    private static final String CLOSE_NOT_USABLE = "a tutorial hint is showing and its Close could not be used";
    private static final String NOT_CLOSED = "a tutorial hint is still showing after its Close was clicked";
    private static final String NOT_KNOWN = "the tutorial hint window is open, but no hint was seen in it";

    private final GameAPI api;
    private final Predicate<GameAction> clicker;
    private final Wait wait;
    private final BooleanSupplier isStopped;
    // The last problem logged, so a retry against the same hint does not log it again.
    private final AtomicReference<String> lastReport = new AtomicReference<>();

    /** For a script thread: clicks through {@code api}, and stops when the thread is interrupted. */
    public TutorialHint(GameAPI api) {
        this(api, click -> {
            api.queueAction(click);
            return true;
        }, Timing::delayUntil, () -> Thread.currentThread().isInterrupted());
    }

    /**
     * For a caller with its own way to click, wait and stop.
     *
     * @param clicker   queues a click, and returns false when it was withheld
     * @param wait      how to wait for the hint to go; should end early once stopped
     * @param isStopped true once the caller must not click any more
     */
    public TutorialHint(GameAPI api, Predicate<GameAction> clicker, Wait wait, BooleanSupplier isStopped) {
        this.api = api;
        this.clicker = clicker;
        this.wait = wait;
        this.isStopped = isStopped;
    }

    /**
     * Closes a showing hint if {@code click} is a click on the home-teleport button; does
     * nothing for any other click, or when the hint interface is not open. Blocks for up to
     * {@value #CLOSE_TIMEOUT_MS} ms.
     *
     * @return whether to go on and queue {@code click}: false only when the caller was stopped
     *         while a hint was being dealt with, never because a hint could not be closed
     */
    public boolean closeBefore(GameAction click) {
        if (!isHomeClick(click)) {
            return true;
        }
        if (!isWindowOpen()) {
            lastReport.set(null);
            return true;
        }
        if (isStopped.getAsBoolean()) {
            return false;
        }
        if (isOnScreen(CLOSE_BUTTON)) {
            closeShowingHint();
        } else if (isOnScreen(CONTINUE_BUTTON)) {
            warnOnce(NOT_CLOSABLE);
        } else if (isNewReport(NOT_KNOWN)) {
            log.info("{} (interface {}); if one is showing, the lodestone network may not open",
                    NOT_KNOWN, HINT_WINDOW.resolve(api.gamevals()));
        }
        return !isStopped.getAsBoolean();
    }

    private void closeShowingHint() {
        int hash = CLOSE_BUTTON.resolve(api.gamevals());
        OptionalInt op = api.getComponentOps(Interfaces.interfaceIdFromHash(hash),
                Interfaces.componentIdFromHash(hash), NO_SUB_INDEX).opNamed(CLOSE_OPTION);
        if (op.isEmpty()) {
            // The list is also empty when the agent could not answer, so this is not "no Close".
            warnOnce(CLOSE_NOT_USABLE);
            return;
        }
        if (!clicker.test(new GameAction(ActionTypes.COMPONENT, op.getAsInt(), NO_SUB_INDEX, hash))) {
            return;
        }
        if (wait.until(() -> !isWindowOpen() || !isOnScreen(CLOSE_BUTTON), CLOSE_TIMEOUT_MS)) {
            lastReport.set(null);
        } else if (!isStopped.getAsBoolean()) {
            warnOnce(NOT_CLOSED);
        }
    }

    private boolean isHomeClick(GameAction click) {
        return click.actionId() == ActionTypes.COMPONENT
                && click.param3() == LodestoneNetwork.HOME_BUTTON.resolve(api.gamevals());
    }

    private boolean isWindowOpen() {
        return api.isInterfaceOpen(HINT_WINDOW.resolve(api.gamevals()));
    }

    private boolean isOnScreen(GamevalRef button) {
        int hash = button.resolve(api.gamevals());
        Component component = api.getComponent(Interfaces.interfaceIdFromHash(hash),
                Interfaces.componentIdFromHash(hash));
        return component != null && component.isVisibleGlobal();
    }

    private void warnOnce(String problem) {
        if (isNewReport(problem)) {
            log.warn("{} (interface {}); the lodestone network may not open",
                    problem, HINT_WINDOW.resolve(api.gamevals()));
        }
    }

    private boolean isNewReport(String problem) {
        return !problem.equals(lastReport.getAndSet(problem));
    }
}
