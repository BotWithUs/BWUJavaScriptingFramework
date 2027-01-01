package com.botwithus.bot.cli.gui.usermode.board;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.api.ScriptManifest;
import com.botwithus.bot.core.runtime.ManifestCategory;

import java.lang.annotation.AnnotationFormatError;
import java.util.Locale;

/**
 * What the Normal-mode screens show about a script: its manifest plus the two
 * facts the picker and inspector need — how many settings it declares and
 * whether it draws its own UI.
 *
 * @param settingsCount number of {@code ConfigField}s the script declares
 * @param hasCustomUi   whether {@code getUI()} returns a UI
 */
public record ScriptInfo(
        String name,
        String author,
        String version,
        ScriptCategory category,
        String description,
        int settingsCount,
        boolean hasCustomUi) {

    /**
     * A script's details from its manifest, or blank ones when it has none or this host
     * cannot read them. Never throws, so a script built for another version costs no more
     * than its own details.
     *
     * @param name the name the runtime registers the script under
     */
    public static ScriptInfo of(ScriptManifest manifest, String name, int settingsCount, boolean hasCustomUi) {
        ScriptInfo blank = new ScriptInfo(name, "", "", ScriptCategory.UNCATEGORIZED, "", settingsCount, hasCustomUi);
        if (manifest == null) {
            return blank;
        }
        try {
            return new ScriptInfo(name, manifest.author(), manifest.version(), ManifestCategory.of(manifest),
                    manifest.description(), settingsCount, hasCustomUi);
        } catch (RuntimeException | LinkageError | AnnotationFormatError e) {
            return blank;
        }
    }

    /** "by Author · v1.0", skipping whichever half is blank. */
    public String byline() {
        StringBuilder sb = new StringBuilder();
        if (!author.isBlank()) {
            sb.append("by ").append(author);
        }
        if (!version.isBlank()) {
            if (!sb.isEmpty()) {
                sb.append(" · ");
            }
            sb.append('v').append(version);
        }
        return sb.toString();
    }

    /** Category label in sentence case, e.g. {@code WOODCUTTING} → "Woodcutting". */
    public String categoryLabel() {
        String raw = category.name().toLowerCase(Locale.ROOT);
        return Character.toUpperCase(raw.charAt(0)) + raw.substring(1);
    }
}
