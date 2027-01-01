package com.botwithus.bot.cli.gui.pages.groups;

import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;

import java.util.List;
import java.util.Optional;

/**
 * Which row of the Start script dialog is highlighted, in a list that can change
 * between any two frames: a load of the scripts folder can finish while the dialog
 * is open, and the user can search.
 *
 * <p>The highlight belongs to a script, not to a row number, so a script listed
 * above it does not take its place. When a load takes the script away, nothing is
 * highlighted until the user picks another, searches, or it comes back. When the
 * user's own search hides it, the first match is highlighted instead, as soon as
 * there is one.</p>
 *
 * <p>Each frame calls {@link #follow}, then any moves, then {@link #drawn}.</p>
 */
final class ScriptHighlight {

    private static final int NONE = -1;

    /** A script in the list: its name, and which of the scripts of that name it is. */
    private record Chosen(String name, int occurrence) {
    }

    /** The script last drawn as highlighted; empty until a first one is. */
    private Optional<Chosen> chosen = Optional.empty();
    private int row;
    private String query = "";
    private boolean isShown;
    /** Whether a new search, not a load, was the last thing to take the chosen script off the list. */
    private boolean isHiddenBySearch;

    /** Starts again on {@code firstRow}, for a list not drawn yet. */
    void startAt(int firstRow) {
        chosen = Optional.empty();
        row = firstRow;
        query = "";
        isShown = false;
        isHiddenBySearch = false;
    }

    /** Finds the highlighted script in this frame's list, which {@code newQuery} filtered. */
    void follow(List<ScriptEntry> visible, String newQuery) {
        boolean wasHighlighted = row != NONE;
        boolean isNewQuery = !newQuery.equals(query);
        query = newQuery;
        if (chosen.isEmpty()) {
            row = visible.isEmpty() ? NONE : Math.clamp(row, 0, visible.size() - 1);
            isShown = false;
            return;
        }
        row = rowOf(chosen.get(), visible);
        isShown = wasHighlighted && row != NONE;
        isHiddenBySearch = row == NONE && (isNewQuery || isHiddenBySearch);
        if (isHiddenBySearch && !visible.isEmpty()) {
            row = 0;
        }
    }

    /** Whether the script {@link #follow} found was highlighted in the last frame too, so the user has seen it so. */
    boolean isShown() {
        return isShown;
    }

    boolean isOn(int index) {
        return row == index;
    }

    Optional<ScriptEntry> in(List<ScriptEntry> visible) {
        return row == NONE ? Optional.empty() : Optional.of(visible.get(row));
    }

    void moveTo(int index) {
        row = index;
    }

    /** Moves down one of {@code count} rows; to the first when none is highlighted. */
    void down(int count) {
        row = Math.min(count - 1, row + 1);
    }

    /** Moves up one of {@code count} rows; to the first when none is highlighted. */
    void up(int count) {
        row = count == 0 ? NONE : Math.max(0, row - 1);
    }

    /** Remembers what was drawn as highlighted. With nothing highlighted, the last script stays remembered. */
    void drawn(List<ScriptEntry> visible) {
        in(visible).ifPresent(entry -> {
            String name = entry.info().name();
            int occurrence = (int) visible.subList(0, row).stream().filter(e -> e.info().name().equals(name)).count();
            chosen = Optional.of(new Chosen(name, occurrence));
        });
    }

    /** The row of {@code script}; of the last one of its name when there are fewer now. */
    private static int rowOf(Chosen script, List<ScriptEntry> visible) {
        int found = NONE;
        int seen = 0;
        for (int i = 0; i < visible.size() && seen <= script.occurrence(); i++) {
            if (visible.get(i).info().name().equals(script.name())) {
                found = i;
                seen++;
            }
        }
        return found;
    }
}
