package com.botwithus.bot.core.launcher;

import com.botwithus.bot.core.launcher.PipeServerIdentity.AccessEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** The rule on its own. Each refused case differs from an accepted one in exactly one fact. */
class PipeServerIdentityTest {

    private static final String USER = "S-1-5-21-1-2-3-1001";
    private static final String OTHER_USER = "S-1-5-21-1-2-3-1002";
    private static final String SYSTEM = "S-1-5-18";
    private static final String EVERYONE = "S-1-1-0";
    private static final String LOW = "S-1-16-4096";
    private static final String BELOW_MEDIUM = "S-1-16-8191";
    private static final String MEDIUM = "S-1-16-8192";
    private static final String HIGH = "S-1-16-12288";
    private static final int PIPE = PipeServerIdentity.DEVICE_NAMED_PIPE;
    private static final int DISK = 0x7;
    /** What Windows 11 reports for a local pipe. */
    private static final int LOCAL_TRAITS = 0x20000;
    private static final int READ_WRITE = 0x12019F;
    private static final int TYPE_DENY = 0x1;
    private static final Optional<List<AccessEntry>> USER_ONLY = Optional.of(List.of(allow(USER)));
    private static final List<AccessEntry> MEDIUM_LABEL = List.of(label(MEDIUM));

    @ParameterizedTest
    @ValueSource(strings = {USER, PipeServerIdentity.ADMINISTRATORS})
    void service_normalOrElevatedOwner_isAccepted(String owner) {
        assertEquals(Optional.empty(),
                new PipeServerIdentity(PIPE, LOCAL_TRAITS, owner, USER_ONLY, MEDIUM_LABEL).refusal(USER));
    }

    @Test
    void highIntegrityLabel_isAccepted() {
        assertEquals(Optional.empty(),
                new PipeServerIdentity(PIPE, LOCAL_TRAITS, USER, USER_ONLY, List.of(label(HIGH))).refusal(USER));
    }

    @ParameterizedTest
    @ValueSource(strings = {OTHER_USER, SYSTEM, EVERYONE, ""})
    void anotherOwner_isRefused(String owner) {
        assertRefused("belongs to another account",
                new PipeServerIdentity(PIPE, LOCAL_TRAITS, owner, USER_ONLY, MEDIUM_LABEL));
    }

    @Test
    void notALocalPipe_isRefused() {
        assertRefused("not a pipe on this computer",
                new PipeServerIdentity(DISK, LOCAL_TRAITS, USER, USER_ONLY, MEDIUM_LABEL));
        assertRefused("not a pipe on this computer", new PipeServerIdentity(PIPE,
                LOCAL_TRAITS | PipeServerIdentity.TRAIT_REMOTE, USER, USER_ONLY, MEDIUM_LABEL));
    }

    static Stream<Arguments> accessListsForOthers() {
        return Stream.of(
                arguments("none at all", Optional.empty()),
                arguments("empty", Optional.of(List.of())),
                arguments("another user", Optional.of(List.of(allow(OTHER_USER)))),
                arguments("the user and everyone", Optional.of(List.of(allow(USER), allow(EVERYONE)))),
                arguments("another kind of entry",
                        Optional.of(List.of(new AccessEntry(TYPE_DENY, 0, READ_WRITE, USER)))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void accessListsForOthers(String what, Optional<List<AccessEntry>> accessList) {
        assertRefused("open to other accounts",
                new PipeServerIdentity(PIPE, LOCAL_TRAITS, USER, accessList, MEDIUM_LABEL));
    }

    static Stream<Arguments> labelsBelowMedium() {
        return Stream.of(
                arguments("no label", List.of()),
                arguments("low", List.of(label(LOW))),
                arguments("just below medium", List.of(label(BELOW_MEDIUM))),
                arguments("two labels", List.of(label(MEDIUM), label(LOW))),
                arguments("not an integrity level", List.of(label(USER))),
                arguments("lower levels may write", List.of(new AccessEntry(AccessEntry.TYPE_LABEL, 0, 0, MEDIUM))),
                arguments("not for the pipe itself", List.of(new AccessEntry(AccessEntry.TYPE_LABEL,
                        AccessEntry.FLAG_INHERIT_ONLY, AccessEntry.POLICY_NO_WRITE_UP, MEDIUM))),
                arguments("another kind of entry", List.of(new AccessEntry(AccessEntry.TYPE_ALLOW, 0,
                        AccessEntry.POLICY_NO_WRITE_UP, MEDIUM))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource
    void labelsBelowMedium(String what, List<AccessEntry> labels) {
        assertRefused("medium integrity", new PipeServerIdentity(PIPE, LOCAL_TRAITS, USER, USER_ONLY, labels));
    }

    private static void assertRefused(String reason, PipeServerIdentity identity) {
        String refusal = identity.refusal(USER).orElse("(accepted)");
        assertTrue(refusal.contains(reason), refusal);
    }

    private static AccessEntry allow(String sid) {
        return new AccessEntry(AccessEntry.TYPE_ALLOW, 0, READ_WRITE, sid);
    }

    private static AccessEntry label(String sid) {
        return new AccessEntry(AccessEntry.TYPE_LABEL, 0, AccessEntry.POLICY_NO_WRITE_UP, sid);
    }
}
