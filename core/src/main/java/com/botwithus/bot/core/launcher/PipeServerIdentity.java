package com.botwithus.bot.core.launcher;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What Windows reports about the pipe behind one open handle, and the rule that
 * says whether it is the current user's launcher service.
 *
 * <p>Windows keeps the owner, the access list and the integrity label with the
 * pipe's name, so they answer for every instance of it, whichever one the handle
 * reached.</p>
 *
 * <p>The rule matches how the launcher service creates its pipes. A change there
 * needs the same change here.</p>
 *
 * @param deviceType   the kind of device behind the handle
 * @param deviceTraits the device's characteristics flags
 * @param owner        the owner's SID string
 * @param accessList   who may use the pipe; empty when it has no access list
 * @param labels       the integrity labels; empty when there is none
 */
record PipeServerIdentity(int deviceType, int deviceTraits, String owner, Optional<List<AccessEntry>> accessList,
                          List<AccessEntry> labels) {

    /** {@code FILE_DEVICE_NAMED_PIPE}. */
    static final int DEVICE_NAMED_PIPE = 0x11;
    /** {@code FILE_REMOTE_DEVICE}. */
    static final int TRAIT_REMOTE = 0x10;
    /** The Administrators group. */
    static final String ADMINISTRATORS = "S-1-5-32-544";
    /** {@code SECURITY_MANDATORY_MEDIUM_RID}. */
    static final long MEDIUM_INTEGRITY = 0x2000;

    private static final Pattern INTEGRITY_SID = Pattern.compile("S-1-16-(\\d{1,10})");

    PipeServerIdentity {
        Objects.requireNonNull(owner, "owner");
        accessList = accessList.map(List::copyOf);
        labels = List.copyOf(labels);
    }

    /**
     * One entry of an access list or label.
     *
     * @param type  the entry's type
     * @param flags its inheritance flags
     * @param mask  its rights, or a label's policy
     * @param sid   the account or integrity level it names; empty for a type this host does not read
     */
    record AccessEntry(int type, int flags, int mask, String sid) {

        /** {@code ACCESS_ALLOWED_ACE_TYPE}. */
        static final int TYPE_ALLOW = 0x0;
        /** {@code SYSTEM_MANDATORY_LABEL_ACE_TYPE}. */
        static final int TYPE_LABEL = 0x11;
        /** {@code INHERIT_ONLY_ACE}: the entry does not apply to the object itself. */
        static final int FLAG_INHERIT_ONLY = 0x8;
        /** {@code SYSTEM_MANDATORY_LABEL_NO_WRITE_UP}. */
        static final int POLICY_NO_WRITE_UP = 0x1;

        private boolean allowsOnly(String userSid) {
            return type == TYPE_ALLOW && sid.equals(userSid);
        }

        private boolean keepsLowerIntegrityOut() {
            Matcher level = INTEGRITY_SID.matcher(sid);
            return type == TYPE_LABEL
                    && (flags & FLAG_INHERIT_ONLY) == 0
                    && (mask & POLICY_NO_WRITE_UP) != 0
                    && level.matches()
                    && Long.parseLong(level.group(1)) >= MEDIUM_INTEGRITY;
        }
    }

    /**
     * @param userSid the current user's SID string
     * @return why this is not the current user's launcher service, or empty when it is
     */
    Optional<String> refusal(String userSid) {
        if (deviceType != DEVICE_NAMED_PIPE || (deviceTraits & TRAIT_REMOTE) != 0) {
            return Optional.of("it is not a pipe on this computer");
        }
        if (!owner.equals(userSid) && !owner.equals(ADMINISTRATORS)) {
            return Optional.of("it belongs to another account");
        }
        if (!isOnlyFor(userSid)) {
            return Optional.of("it is open to other accounts");
        }
        if (labels.size() != 1 || !labels.getFirst().keepsLowerIntegrityOut()) {
            return Optional.of("its server does not run at medium integrity or higher");
        }
        return Optional.empty();
    }

    private boolean isOnlyFor(String userSid) {
        return accessList.filter(entries -> !entries.isEmpty()
                && entries.stream().allMatch(entry -> entry.allowsOnly(userSid))).isPresent();
    }
}
