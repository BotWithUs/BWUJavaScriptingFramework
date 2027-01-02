package com.botwithus.bot.cli.gui.pages.installed;

import com.botwithus.bot.cli.gui.nav.PageId;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * What the page remembers between frames (filters, the selected script and
 * tab, an armed "Stop everywhere", open stack traces, the Start-on dialog) and
 * the one place its clicks turn into model calls. Render thread only.
 */
final class InstalledState {

    /** The detail pane's two tabs. */
    enum DetailTab { CLIENTS, ABOUT }

    /**
     * How long an armed stop's confirm stays disabled: Windows' default
     * double-click time, which is longer than Dear ImGui's own.
     */
    private static final float CONFIRM_WAIT_SECONDS = 0.5f;
    /**
     * The most one frame takes off that wait. Dear ImGui hands over queued input
     * in steps, so a press made during a slow frame can arrive a frame after it.
     */
    private static final float MAX_COUNTED_FRAME_SECONDS = 0.1f;

    private final InstalledModel model;
    private final Consumer<PageId> navigate;
    private final Consumer<String> storeShower;
    private final Set<Path> openTraces = new HashSet<>();
    private final Set<String> ticked = new LinkedHashSet<>();
    private InstalledQuery query = InstalledQuery.DEFAULT;
    private String selectedKey;
    private DetailTab tab = DetailTab.CLIENTS;
    private String armedStopKey;
    private float confirmWaitLeft;
    private String startOnKey;
    private boolean isStartOnPending;

    /**
     * @param navigate    switches the Advanced page
     * @param storeShower opens the Script Store on one script, by its catalogue id
     */
    InstalledState(InstalledModel model, Consumer<PageId> navigate, Consumer<String> storeShower) {
        this.model = model;
        this.navigate = navigate;
        this.storeShower = storeShower;
    }

    InstalledModel model() {
        return model;
    }

    // ── Filters and selection ──────────────────────────────────────────────

    InstalledQuery query() {
        return query;
    }

    void setQuery(InstalledQuery next) {
        query = next;
    }

    /**
     * The script the detail pane shows: the one picked, while it is still
     * listed, else the first row that passes the filters.
     */
    Optional<InstalledScript> selected(InstalledView view, List<InstalledScript> shown) {
        Optional<InstalledScript> picked = selectedKey == null ? Optional.empty() : view.find(selectedKey);
        if (picked.isPresent()) {
            return picked;
        }
        return shown.stream().findFirst();
    }

    boolean isSelected(InstalledScript script, Optional<InstalledScript> selected) {
        return selected.map(s -> s.key().equals(script.key())).orElse(false);
    }

    void select(String key) {
        selectedKey = key;
    }

    DetailTab tab() {
        return tab;
    }

    void showTab(DetailTab next) {
        tab = next;
    }

    // ── Stop everywhere, with an inline confirm ────────────────────────────

    boolean isStopArmed(String key) {
        return key.equals(armedStopKey);
    }

    /**
     * The first click on Stop everywhere asks; a later one, on the confirm
     * button, stops. The confirm appears where that first click was, so it takes
     * no press until {@link #canConfirmStop}.
     */
    void armStop(String key) {
        armedStopKey = key;
        confirmWaitLeft = CONFIRM_WAIT_SECONDS;
    }

    /**
     * Counts down to the confirm. Call once a frame, before anything is drawn.
     * A press that comes too early starts the wait again. A press made during a
     * slow frame arrives with that frame or soon after it, so it is judged by the
     * time before this frame, and a slow frame counts only in part.
     *
     * @param isPressed a mouse press began this frame
     */
    void passFrame(float seconds, boolean isPressed) {
        if (canConfirmStop()) {
            return;
        }
        confirmWaitLeft = isPressed ? CONFIRM_WAIT_SECONDS
                : confirmWaitLeft - Math.min(seconds, MAX_COUNTED_FRAME_SECONDS);
    }

    /** Whether the armed stop's confirm takes a press yet, rather than the rest of a double-click. */
    boolean canConfirmStop() {
        return confirmWaitLeft <= 0f;
    }

    void disarmStop() {
        armedStopKey = null;
    }

    void confirmStop(String key) {
        armedStopKey = null;
        model.stopEverywhere(key);
    }

    // ── Stack traces ───────────────────────────────────────────────────────

    boolean isTraceOpen(Path jar) {
        return openTraces.contains(jar);
    }

    void toggleTrace(Path jar) {
        if (!openTraces.remove(jar)) {
            openTraces.add(jar);
        }
    }

    // ── Start on… dialog ───────────────────────────────────────────────────

    void openStartOn(String key) {
        startOnKey = key;
        ticked.clear();
        isStartOnPending = true;
    }

    /** True once, on the frame after {@link #openStartOn}: the dialog opens its popup then. */
    boolean takeStartOnOpening() {
        boolean was = isStartOnPending;
        isStartOnPending = false;
        return was;
    }

    Optional<String> startOnKey() {
        return Optional.ofNullable(startOnKey);
    }

    boolean isTicked(String clientId) {
        return ticked.contains(clientId);
    }

    void toggleTick(String clientId) {
        if (!ticked.remove(clientId)) {
            ticked.add(clientId);
        }
    }

    /** The ticked clients that can still take the script; one may have disconnected since it was ticked. */
    List<String> tickedAmong(List<StartTarget> targets) {
        return targets.stream()
                .filter(t -> t.isSelectable() && ticked.contains(t.clientId()))
                .map(StartTarget::clientId)
                .toList();
    }

    void closeStartOn() {
        startOnKey = null;
        ticked.clear();
    }

    /** Starts on the ticked clients, then shows the script's Clients tab so the starts can be watched. */
    void confirmStartOn(String key, List<String> clientIds) {
        closeStartOn();
        if (!clientIds.isEmpty()) {
            model.startOn(key, clientIds);
        }
        selectedKey = key;
        tab = DetailTab.CLIENTS;
    }

    // ── Navigation ─────────────────────────────────────────────────────────

    /** The Store is where a script is installed again or updated, and where more are found. */
    void openStore() {
        navigate.accept(PageId.STORE);
    }

    /**
     * Install again and Update: the Store with {@code script} picked, when the
     * host knows its catalogue id, else the Store as it was.
     */
    void showInStore(InstalledScript script) {
        script.provenance().catalogueId().ifPresentOrElse(storeShower, this::openStore);
    }

    void openManagement() {
        navigate.accept(PageId.MANAGEMENT);
    }
}
