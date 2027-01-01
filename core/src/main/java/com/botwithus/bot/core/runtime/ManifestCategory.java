package com.botwithus.bot.core.runtime;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.api.ScriptManifest;

/** The category a script declares, for a script that may be built against a later API. */
public final class ManifestCategory {

    private ManifestCategory() {}

    /**
     * {@code manifest}'s category, or {@link ScriptCategory#UNCATEGORIZED} when it names one
     * that this host's API does not have. Not {@link ScriptCategory#OTHER}, which is an
     * author's own choice.
     */
    public static ScriptCategory of(ScriptManifest manifest) {
        try {
            return manifest.category();
        } catch (EnumConstantNotPresentException e) {
            return ScriptCategory.UNCATEGORIZED;
        }
    }
}
