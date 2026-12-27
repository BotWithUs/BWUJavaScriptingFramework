package com.botwithus.bot.cli.gui;

import com.botwithus.bot.cli.settings.HostSettings;
import com.botwithus.bot.cli.settings.SettingKeys;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Animations follow the "Reduce motion" setting: with it off they move by frame
 * time, with it on they snap. Driven through a real settings file and a
 * stand-in frame clock, so no ImGui context is needed.
 */
class MotionTest {

    private static final float EPSILON = 1e-5f;
    /** One frame of 0.1 s at speed 5 covers half the distance. */
    private static final double FRAME_S = 0.1;
    private static final float SPEED = 5f;
    private static final float DURATION_S = 0.2f;
    /** A quarter of a 1 Hz pulse: the sine's peak. */
    private static final double QUARTER_TURN_S = 0.25;

    /** Longer than any unused fade is kept: the grace time and the wait for the next look. */
    private static final double LONG_GONE_S = 2 * Motion.GRACE_S;
    private static final int TOASTS = 1_000;
    private static final String LIVE = "btn:live";

    @TempDir
    Path dir;

    private double seconds = QUARTER_TURN_S;

    private HostSettings settings;
    private Motion motion;

    @BeforeEach
    void open() {
        settings = HostSettings.open(dir);
        motion = Motion.following(settings, new Motion.FrameClock(() -> FRAME_S, () -> seconds));
    }

    @AfterEach
    void close() {
        settings.close();
    }

    @Test
    void withFullMotion_aFadeMovesPartWayEachFrame() {
        motion.step("fade", 0f, SPEED);

        assertEquals(0.5f, motion.step("fade", 1f, SPEED), EPSILON);
        assertEquals(0.75f, motion.step("fade", 1f, SPEED), EPSILON);
    }

    @Test
    void withReducedMotion_aFadeLandsOnItsTargetAtOnce() {
        motion.step("fade", 0f, SPEED);
        settings.set(SettingKeys.REDUCE_MOTION, true);

        assertTrue(motion.isReduced());
        assertEquals(1f, motion.step("fade", 1f, SPEED), EPSILON);
    }

    @Test
    void turningReducedMotionOff_resumesEasingFromWhereTheSnapLeftIt() {
        settings.set(SettingKeys.REDUCE_MOTION, true);
        motion.step("fade", 1f, SPEED);
        settings.set(SettingKeys.REDUCE_MOTION, false);

        assertFalse(motion.isReduced());
        assertEquals(0.5f, motion.step("fade", 0f, SPEED), EPSILON);
    }

    @Test
    void aPulseMovesWithFullMotion_andHoldsStillWhenReduced() {
        float moving = motion.pulse(1.0);
        settings.set(SettingKeys.REDUCE_MOTION, true);

        assertAll(
                () -> assertEquals(1f, moving, EPSILON),
                () -> assertEquals(0.5f, motion.pulse(1.0), EPSILON));
    }

    @Test
    void aSlideEasesWithFullMotion_andIsOutOrInWhenReduced() {
        float easing = motion.ease(0.5f);
        settings.set(SettingKeys.REDUCE_MOTION, true);

        assertAll(
                () -> assertEquals(0.875f, easing, EPSILON),
                () -> assertEquals(0f, motion.ease(0f), EPSILON),
                () -> assertEquals(1f, motion.ease(0.01f), EPSILON));
    }

    @Test
    void aDrawerAdvancesByFrameTime_andJumpsToItsEndWhenReduced() {
        float opening = motion.advance(0f, true, DURATION_S);
        float closing = motion.advance(1f, false, DURATION_S);
        settings.set(SettingKeys.REDUCE_MOTION, true);

        assertAll(
                () -> assertEquals(0.5f, opening, EPSILON),
                () -> assertEquals(0.5f, closing, EPSILON),
                () -> assertEquals(1f, motion.advance(0f, true, DURATION_S), EPSILON),
                () -> assertEquals(0f, motion.advance(1f, false, DURATION_S), EPSILON));
    }

    // Fails if fades are never dropped: every toast ever shown would still be stored.
    @Test
    void theFadesOfWidgetsThatAreGone_areDropped_andTheOneStillDrawnIsKept() {
        showToastsOnce();

        drawFor(LONG_GONE_S);

        assertEquals(1, motion.fadeCount(), "only the button still on screen");
    }

    // Fails if only the easing path drops fades: reduced motion stores them too.
    @Test
    void withReducedMotion_theFadesOfWidgetsThatAreGone_areDroppedToo() {
        settings.set(SettingKeys.REDUCE_MOTION, true);
        showToastsOnce();

        drawFor(LONG_GONE_S);

        assertEquals(1, motion.fadeCount(), "only the button still on screen");
    }

    // Fails if a fade is dropped for having settled: the hover would snap to 1.
    @Test
    void aSettledFadeStillDrawn_fadesOnTheNextHover_howeverLongItRested() {
        drawFor(LONG_GONE_S);

        nextFrame(FRAME_S);
        assertEquals(0.5f, motion.step(LIVE, 1f, SPEED), EPSILON);
    }

    // Fails if age alone decides: the first widget of the late frame would drop the others mid-fade.
    @Test
    void aFadeInProgress_survivesAFrameLongerThanTheGraceTime() {
        motion.step(LIVE, 0f, SPEED);
        nextFrame(FRAME_S);
        assertEquals(0.5f, motion.step(LIVE, 1f, SPEED), EPSILON);

        nextFrame(LONG_GONE_S);
        motion.step("drawn first", 0f, SPEED);

        assertEquals(0.75f, motion.step(LIVE, 1f, SPEED), EPSILON);
    }

    // Fails if fades are dropped as soon as they miss a frame.
    @Test
    void aFadeHiddenForLessThanTheGraceTime_carriesOnFromWhereItWas() {
        motion.step("hidden", 0f, SPEED);

        drawFor(Motion.GRACE_S / 2);

        assertEquals(0.5f, motion.step("hidden", 1f, SPEED), EPSILON);
    }

    // Fails if holding does not count as use (the fade would snap to 0), or if it moves the fade.
    @Test
    void aHeldFade_waitsWhereItWas_andHoldingNothingStoresNothing() {
        motion.step("held", 1f, SPEED);
        for (double end = seconds + LONG_GONE_S; seconds < end; ) {
            nextFrame(FRAME_S);
            motion.hold("held");
            motion.hold("never stepped");
        }

        assertEquals(1, motion.fadeCount());
        assertEquals(0.5f, motion.step("held", 0f, SPEED), EPSILON);
    }

    private void showToastsOnce() {
        for (int id = 0; id < TOASTS; id++) {
            motion.step("btn:##toast-x-" + id, 0f, SPEED);
        }
        assertEquals(TOASTS, motion.fadeCount());
    }

    /** Draws only the live button, at rest, frame by frame for {@code duration} seconds. */
    private void drawFor(double duration) {
        for (double end = seconds + duration; seconds < end; ) {
            nextFrame(FRAME_S);
            motion.step(LIVE, 0f, SPEED);
        }
    }

    private void nextFrame(double after) {
        seconds += after;
    }
}
