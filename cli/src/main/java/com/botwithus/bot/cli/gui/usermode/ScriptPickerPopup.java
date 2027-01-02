package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.cli.events.ClientKey;
import com.botwithus.bot.cli.gui.CategoryStyle;
import com.botwithus.bot.cli.gui.Controls;
import com.botwithus.bot.cli.gui.Controls.Tone;
import com.botwithus.bot.cli.gui.ImGuiTheme;
import com.botwithus.bot.cli.gui.Icons;
import com.botwithus.bot.cli.gui.usermode.board.ClientView;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.ScriptInfo;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import imgui.ImDrawList;
import imgui.ImFont;
import imgui.ImGui;
import imgui.ImGuiIO;
import imgui.flag.ImGuiChildFlags;
import imgui.flag.ImGuiCol;
import imgui.flag.ImGuiHoveredFlags;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;
import imgui.flag.ImGuiStyleVar;
import imgui.flag.ImGuiWindowFlags;
import imgui.type.ImString;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * The Start Script modal: search, category pills, a grouped list on the left and
 * the highlighted script's details on the right. Keyboard first — the search box
 * has focus on open, ↑↓ move, Enter or a double click starts, Esc closes.
 *
 * <p>Arrow keys are handled here rather than by ImGui's keyboard navigation
 * (the window opts out of it), so ↑↓ move the highlight while the cursor stays
 * in the search box.</p>
 *
 * <p>"Your subscriptions" sits above the local categories. A subscription that is
 * already installed is listed there only — its local row is hidden — and starts
 * the installed copy. One that is not installed stays open after Start while it
 * installs, shows its progress, and closes itself once the script is on the
 * client; a failed install stays open with the installer's message in the
 * details pane.</p>
 */
final class ScriptPickerPopup {

    /** What the user chose. */
    record Pick(ClientKey client, PickerRow row, boolean reviewSettings) {}

    /**
     * Which script a row stands for, wherever the list puts it and whatever its state.
     *
     * @param id the subscription's id, or the local entry's key
     */
    private record RowId(boolean isSubscription, String id) {

        static RowId of(PickerRow row) {
            return switch (row) {
                case PickerRow.Local local -> new RowId(false, String.valueOf(local.entry().key()));
                case PickerRow.Subscribed sub -> new RowId(true, sub.entry().id());
            };
        }
    }

    /**
     * The installed copy a row starts, which tells that a local row and a subscription are one
     * script. The key alone does not: a reload can give it to another script while the picker is open.
     */
    private record LocalCopy(int key, String name) {

        static Optional<LocalCopy> of(PickerRow row) {
            return switch (row) {
                case PickerRow.Local local ->
                        Optional.of(new LocalCopy(local.entry().key(), local.entry().info().name()));
                case PickerRow.Subscribed sub -> sub.entry().localKey().stream()
                        .mapToObj(key -> new LocalCopy(key, sub.entry().name())).findFirst();
            };
        }
    }

    private static final String POPUP_ID = "##start-script";
    private static final int QUERY_CAPACITY = 128;
    private static final float WIDTH_EM = 45.33f;
    private static final float HEIGHT_EM = 31.33f;
    private static final float SEARCH_HEIGHT_EM = 2.4f;
    private static final float ROW_TILE_EM = 1.867f;
    private static final float DETAIL_TILE_EM = 2.667f;
    private static final float DESC_CH = 40f;
    private static final float LINE = 1.35f;
    private static final String ALL = "All";
    private static final String SUBSCRIPTIONS = "Subscriptions";
    /** The highlighted row when there is none. */
    private static final int NONE = -1;

    private final Controls ui;
    private final SubscriptionRows subscriptionRows;
    private final ImString query = new ImString(QUERY_CAPACITY);
    private boolean pendingOpen;
    private boolean focusSearch;
    /** Whether the last press of the left button landed inside the picker. */
    private boolean pressedInside;
    /** Whether the last frame had the release of such a press, which took the keyboard from the search box. */
    private boolean releasedInside;
    private boolean open;
    private ClientKey client;
    private String account;
    private List<ScriptEntry> catalog = List.of();
    private SubscriptionGroup group = new SubscriptionGroup.Pending();
    private String category = ALL;
    private int highlighted;
    /**
     * The script last highlighted, which keeps the highlight wherever the list puts it.
     * It is remembered while it is off the list; empty until the next list has a row.
     */
    private Optional<PickerRow> chosen = Optional.empty();
    private boolean scrollToHighlight;
    /** The script the last press of the left button landed on; empty when it landed anywhere else. */
    private Optional<RowId> pressed = Optional.empty();
    private boolean review;
    /** The subscription whose install this picker started and is waiting on, or {@code null}. */
    private String awaitingInstall;

    ScriptPickerPopup(Controls ui) {
        this.ui = ui;
        this.subscriptionRows = new SubscriptionRows(ui);
    }

    void open(ClientView view, List<ScriptEntry> scripts) {
        client = view.id();
        account = CardText.title(view);
        catalog = scripts.stream()
                .sorted(Comparator.comparing((ScriptEntry e) -> e.info().category().ordinal()))
                .toList();
        query.set("");
        category = ALL;
        highlight(0);
        pressed = Optional.empty();
        review = false;
        awaitingInstall = null;
        pendingOpen = true;
    }

    boolean isOpen() {
        return open || pendingOpen;
    }

    /**
     * Highlights row {@code index} of the next list drawn, whichever script that is.
     * Package-private: the dev preview's seam for highlighting a row, as ↑↓ would.
     */
    void highlight(int index) {
        highlighted = index;
        chosen = Optional.empty();
    }

    /**
     * Package-private: the dev preview's seam for typing into the search box. It
     * holds only on the frame the picker opens, before the box takes the keyboard.
     */
    void search(String text) {
        query.set(text);
        highlight(0);
    }

    /**
     * Renders the modal if open; returns the pick on the frame the user starts one.
     *
     * @param subscriptions the "Your subscriptions" group for a client id; asked every frame
     */
    Optional<Pick> render(Function<ClientKey, SubscriptionGroup> subscriptions) {
        boolean isOpening = pendingOpen;
        if (isOpening) {
            ImGui.openPopup(POPUP_ID);
            pendingOpen = false;
            focusSearch = true;
        }
        placeWindow();
        pushModalStyle();
        int flags = ImGuiWindowFlags.NoTitleBar | ImGuiWindowFlags.NoResize | ImGuiWindowFlags.NoMove
                | ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoNavInputs | ImGuiWindowFlags.NoSavedSettings;
        open = ImGui.beginPopupModal(POPUP_ID, flags);
        popModalStyle();
        if (!open) {
            return Optional.empty();
        }
        if (client == null) {
            // ImGui still has this modal on its popup stack (e.g. this picker was
            // rebuilt while it was up) but nothing opened it here: close it rather
            // than draw a picker for no client.
            ImGui.closeCurrentPopup();
            ImGui.endPopup();
            open = false;
            return Optional.empty();
        }
        group = subscriptions.apply(client);
        followInstall();
        Optional<Pick> pick = renderContent(isOpening);
        boolean closes = !open || pick.map(this::closesOnPick).orElse(false);
        if (closes) {
            ImGui.closeCurrentPopup();
            open = false;
            client = null;
        }
        ImGui.endPopup();
        return pick;
    }

    /**
     * A pick that starts something now closes the picker. One that starts an install
     * keeps it open, so the user sees it install, and {@link #followInstall} closes it
     * once the script is on the client.
     */
    private boolean closesOnPick(Pick pick) {
        return switch (pick.row()) {
            case PickerRow.Local ignored -> true;
            case PickerRow.Subscribed sub -> {
                if (!sub.entry().state().needsInstall()) {
                    yield true;
                }
                awaitingInstall = sub.entry().id();
                yield false;
            }
        };
    }

    /** Closes the picker once the install it started lands; stops waiting if it failed. */
    private void followInstall() {
        if (awaitingInstall == null) {
            return;
        }
        Optional<SubscriptionState> state = group.entries().stream()
                .filter(e -> e.id().equals(awaitingInstall))
                .map(SubscriptionEntry::state)
                .findFirst();
        if (state.isEmpty()) {
            awaitingInstall = null;
            return;
        }
        switch (state.get()) {
            case SubscriptionState.Installed ignored -> {
                awaitingInstall = null;
                open = false;
            }
            case SubscriptionState.UpdateAvailable ignored -> {
                awaitingInstall = null;
                open = false;
            }
            case SubscriptionState.Installing ignored -> { }
            // Still NotInstalled means the board has not marked it yet (the pick
            // was this frame); anything else ends the wait.
            case SubscriptionState.NotInstalled ignored -> { }
            case SubscriptionState.Failed ignored -> awaitingInstall = null;
        }
    }

    private void placeWindow() {
        var vp = ImGui.getMainViewport();
        float fs = ui.fonts().body().getFontSize();
        float margin = ui.m().u(5) * 2f;
        float w = Math.min(fs * WIDTH_EM, vp.getSizeX() - margin);
        float h = Math.min(fs * HEIGHT_EM, vp.getSizeY() - margin);
        ImGui.setNextWindowSize(w, h);
        ImGui.setNextWindowPos(vp.getPosX() + (vp.getSizeX() - w) * 0.5f, vp.getPosY() + (vp.getSizeY() - h) * 0.5f);
    }

    private void pushModalStyle() {
        ImGuiTheme.Metrics m = ui.m();
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 0f, 0f);
        ImGui.pushStyleVar(ImGuiStyleVar.PopupRounding, m.radiusXl());
        ImGui.pushStyleVar(ImGuiStyleVar.PopupBorderSize, m.hairline());
        Controls.pushColor(ImGuiCol.PopupBg, ImGuiTheme.COL_ELEVATED);
        Controls.pushColor(ImGuiCol.Border, ImGuiTheme.COL_BORDER);
        Controls.pushColor(ImGuiCol.ModalWindowDimBg, ImGuiTheme.COL_SCRIM);
    }

    private static void popModalStyle() {
        ImGui.popStyleColor(3);
        ImGui.popStyleVar(3);
    }

    // ── Content ────────────────────────────────────────────────────────────

    /**
     * Draws the picker; returns the row to start, if the user asked for one. A key
     * pressed in the frame the picker opens may be the one that opened it, so Enter
     * starts nothing in that frame ({@code isOpening}).
     */
    private Optional<Pick> renderContent(boolean isOpening) {
        float x = ImGui.getWindowPosX();
        float y = ImGui.getWindowPosY();
        float w = ImGui.getWindowWidth();
        float h = ImGui.getWindowHeight();
        List<PickerRow> visible = filtered();
        boolean wasHighlighted = highlighted != NONE;
        followHighlight(visible);
        int followed = highlighted;
        boolean startByKey = handleKeys(visible) && !isOpening;
        // After the arrow keys: Enter in the same frame starts the row they moved to. A script
        // that only now came onto the list was not highlighted yet when the key was pressed.
        boolean isStartable = wasHighlighted || highlighted != followed;
        Optional<PickerRow> current = isStartable ? highlightedRow(visible) : Optional.empty();
        // Enter makes the search box let go of the keyboard; when the picker stays open, the user may still type.
        focusSearch |= startByKey;
        // A press that already follows the last click must not lose its button to the search box.
        focusSearch |= releasedInside && !ImGui.isMouseDown(ImGuiMouseButton.Left);
        boolean isPressed = ImGui.isMouseClicked(ImGuiMouseButton.Left);
        pressedInside = isPressed ? ImGui.isWindowHovered(ImGuiHoveredFlags.ChildWindows) : pressedInside;
        releasedInside = pressedInside && ImGui.isMouseReleased(ImGuiMouseButton.Left);
        float headerH = renderHeader(x, y, w, visible, isPressed && pressedInside && !ImGui.isAnyItemActive());
        float footerH = ui.m().u(3) * 2f + ui.m().controlHeight();
        float bodyH = h - headerH - footerH;
        Optional<PickerRow> doubled = doubleClicked(renderBody(visible, x, y + headerH, w, bodyH));
        boolean startByButton = renderFooter(current, x, y + h - footerH, w);
        Optional<PickerRow> started = startByKey || startByButton ? current : doubled;
        return started.filter(PickerRow::isChoosable).map(row -> new Pick(client, row, review));
    }

    /**
     * {@code row}, the one pressed in this frame, when that press makes a double click
     * and the press before it landed on the same script. ImGui tells a double click by
     * time and distance alone, so the first press may have been on another script or
     * on whatever opened the picker.
     */
    private Optional<PickerRow> doubleClicked(Optional<PickerRow> row) {
        if (!ImGui.isMouseClicked(ImGuiMouseButton.Left)) {
            return Optional.empty();
        }
        Optional<RowId> before = pressed;
        pressed = row.map(RowId::of);
        boolean isDouble = ImGui.isMouseDoubleClicked(ImGuiMouseButton.Left) && pressed.equals(before);
        return isDouble ? row : Optional.empty();
    }

    /** Finds the highlighted script in this frame's list; with none chosen yet, takes the row asked for. */
    private void followHighlight(List<PickerRow> visible) {
        int row = chosen.map(script -> rowOf(script, visible))
                .orElseGet(() -> Math.min(Math.max(0, highlighted), visible.size() - 1));
        choose(visible, row);
    }

    private void choose(List<PickerRow> visible, int row) {
        highlighted = row;
        chosen = highlightedRow(visible).or(() -> chosen);
    }

    private Optional<PickerRow> highlightedRow(List<PickerRow> visible) {
        boolean isListed = highlighted != NONE && highlighted < visible.size();
        return isListed ? Optional.of(visible.get(highlighted)) : Optional.empty();
    }

    /**
     * The row of {@code script}: the highlighted one if it still is that script, so that the
     * arrows get past two rows of one id; else the first with its id; else the first that starts
     * its local copy, since a script changes its kind of row when its subscription comes or goes.
     */
    private int rowOf(PickerRow script, List<PickerRow> visible) {
        RowId id = RowId.of(script);
        if (highlightedRow(visible).map(RowId::of).filter(id::equals).isPresent()) {
            return highlighted;
        }
        int row = firstRow(visible, other -> RowId.of(other).equals(id));
        Optional<LocalCopy> copy = LocalCopy.of(script);
        return row != NONE || copy.isEmpty() ? row : firstRow(visible, other -> LocalCopy.of(other).equals(copy));
    }

    private static int firstRow(List<PickerRow> visible, Predicate<PickerRow> isWanted) {
        return IntStream.range(0, visible.size()).filter(i -> isWanted.test(visible.get(i))).findFirst().orElse(NONE);
    }

    private boolean handleKeys(List<PickerRow> visible) {
        if (ImGui.isKeyPressed(ImGuiKey.Escape, false)) {
            open = false;
            return false;
        }
        if (ImGui.isKeyPressed(ImGuiKey.DownArrow)) {
            choose(visible, Math.min(visible.size() - 1, highlighted + 1));
            scrollToHighlight = true;
        }
        if (ImGui.isKeyPressed(ImGuiKey.UpArrow)) {
            choose(visible, Math.min(visible.size() - 1, Math.max(0, highlighted - 1)));
            scrollToHighlight = true;
        }
        return ImGui.isKeyPressed(ImGuiKey.Enter, false) || ImGui.isKeyPressed(ImGuiKey.KeypadEnter, false);
    }

    /** Subscriptions first, then local scripts less any that a subscription row already stands for. */
    private List<PickerRow> filtered() {
        String q = query.get().strip().toLowerCase(Locale.ROOT);
        List<PickerRow> out = new ArrayList<>();
        if (showsSubscriptions()) {
            for (SubscriptionEntry s : group.entries()) {
                PickerRow row = new PickerRow.Subscribed(s);
                if (row.matches(q)) {
                    out.add(row);
                }
            }
        }
        if (SUBSCRIPTIONS.equals(category)) {
            return out;
        }
        for (ScriptEntry e : localRows()) {
            boolean inCategory = ALL.equals(category) || e.info().categoryLabel().equals(category);
            PickerRow row = new PickerRow.Local(e);
            if (inCategory && row.matches(q)) {
                out.add(row);
            }
        }
        return out;
    }

    private boolean showsSubscriptions() {
        return ALL.equals(category) || SUBSCRIPTIONS.equals(category);
    }

    /** The local catalogue without the scripts listed under "Your subscriptions", so none shows twice. */
    private List<ScriptEntry> localRows() {
        Set<Integer> claimed = new HashSet<>();
        for (SubscriptionEntry s : group.entries()) {
            s.localKey().ifPresent(key -> listedKey(key, s.localName()).ifPresent(claimed::add));
        }
        return catalog.stream().filter(e -> !claimed.contains(e.key())).toList();
    }

    /**
     * The key, in the list this picker was opened with, of the script that the latest load knows as
     * {@code key} and {@code name}. A reload may have moved it, so, as the board does to start a row,
     * the key is trusted only while it has that name; else the first script loaded with the name is it.
     */
    private Optional<Integer> listedKey(int key, String name) {
        List<Integer> named = catalog.stream()
                .filter(e -> e.info().name().equals(name))
                .map(ScriptEntry::key)
                .sorted()
                .toList();
        return named.contains(key) ? Optional.of(key) : named.stream().findFirst();
    }

    private float renderHeader(float x, float y, float w, List<PickerRow> visible, boolean isFreshPress) {
        ImGuiTheme.Metrics m = ui.m();
        ImDrawList draw = ImGui.getWindowDrawList();
        float left = x + m.u(4);
        float inner = w - m.u(4) * 2f;
        float rowY = y + m.u(4);
        float rowH = m.controlHeight();
        ImFont title = ui.fonts().bodyMedium();
        String heading = "Start a script";
        ui.textCentredY(draw, title, left, rowY, rowH, ImGuiTheme.COL_FG, heading);
        String on = " on " + account;
        float onX = left + ui.width(title, heading);
        ui.textCentredY(draw, ui.fonts().body(), onX, rowY, rowH, ImGuiTheme.COL_FG2,
                ui.ellipsize(ui.fonts().body(), on, inner - ui.width(title, heading) - rowH - m.u(2)));
        ImGui.setCursorScreenPos(x + w - m.u(4) - rowH, rowY);
        if (ui.button("##picker-close", Icons.XMARK, "", Tone.ICON, true)) {
            open = false;
        }
        float searchY = rowY + rowH + m.u(3);
        float searchH = ui.fonts().body().getFontSize() * SEARCH_HEIGHT_EM;
        ImGui.setCursorScreenPos(left, searchY);
        int total = group.entries().size() + localRows().size();
        if (searchBox("Search " + total + " scripts", inner, searchH, isFreshPress)) {
            highlight(0);
        }
        focusSearch = false;
        float pillsY = searchY + searchH + m.u(3);
        renderPills(left, pillsY, inner);
        return pillsY + m.controlSmallHeight() + m.u(3) - y;
    }

    /**
     * Draws the search box; returns whether its text changed. A held Enter repeats, and each
     * repeat would make the box let go of the keyboard, so for the box alone it does not repeat.
     *
     * <p>The box takes the keyboard a frame after it is asked to. A press elsewhere in that very frame
     * ({@code isFreshPress}) would be lost, so there the box goes by another id, which takes nothing.</p>
     */
    private boolean searchBox(String hint, float width, float height, boolean isFreshPress) {
        float x = ImGui.getCursorScreenPosX();
        float y = ImGui.getCursorScreenPosY();
        boolean isPressedElsewhere = isFreshPress && !ImGui.isMouseHoveringRect(x, y, x + width, y + height);
        String id = isPressedElsewhere ? "##picker-search-idle" : "##picker-search";
        ImGuiIO io = ImGui.getIO();
        float repeatDelay = io.getKeyRepeatDelay();
        if (ImGui.isKeyDown(ImGuiKey.Enter) || ImGui.isKeyDown(ImGuiKey.KeypadEnter)) {
            io.setKeyRepeatDelay(Float.MAX_VALUE);
        }
        try {
            return ui.searchBox(id, query, hint, width, height, focusSearch);
        } finally {
            io.setKeyRepeatDelay(repeatDelay);
        }
    }

    private void renderPills(float x, float y, float maxW) {
        Set<String> labels = new LinkedHashSet<>();
        labels.add(ALL);
        if (!group.entries().isEmpty()) {
            labels.add(SUBSCRIPTIONS);
        }
        for (ScriptEntry e : localRows()) {
            labels.add(e.info().categoryLabel());
        }
        float px = x;
        for (String label : labels) {
            float pw = pillWidth(label);
            if (px + pw > x + maxW) {
                break;
            }
            if (pill(label, px, y, pw)) {
                category = label;
                highlight(0);
            }
            px += pw + ui.m().u(1.5f);
        }
    }

    private float pillWidth(String label) {
        return ui.width(ui.fonts().captionMedium(), label) + ui.m().u(2.5f) * 2f;
    }

    private boolean pill(String label, float x, float y, float w) {
        ImGuiTheme.Metrics m = ui.m();
        float h = m.controlSmallHeight();
        ImGui.setCursorScreenPos(x, y);
        boolean clicked = ImGui.invisibleButton("##pill-" + label, w, h);
        float t = ui.motion().step("pill:" + label, ImGui.isItemHovered() ? 1f : 0f, 1f / ImGuiTheme.DURATION_FAST_S);
        boolean on = label.equals(category);
        ImDrawList draw = ImGui.getWindowDrawList();
        int bg = on ? ImGuiTheme.COL_FG : Controls.scaleAlpha(ImGuiTheme.COL_SURFACE, t);
        int border = on ? ImGuiTheme.COL_FG : ImGuiTheme.COL_BORDER;
        int fg = on ? ImGuiTheme.COL_BG : Controls.lerp(ImGuiTheme.COL_FG2, ImGuiTheme.COL_FG, t);
        draw.addRectFilled(x, y, x + w, y + h, bg, h * 0.5f);
        draw.addRect(x + 0.5f, y + 0.5f, x + w - 0.5f, y + h - 0.5f, border, h * 0.5f);
        ui.textCentredY(draw, ui.fonts().captionMedium(), x + m.u(2.5f), y, h, fg, label);
        return clicked;
    }

    // ── Body: list + details ───────────────────────────────────────────────

    /** Draws the list and the details; returns the row pressed in this frame. */
    private Optional<PickerRow> renderBody(List<PickerRow> visible, float x, float y, float w, float h) {
        ImDrawList draw = ImGui.getWindowDrawList();
        float half = w * 0.5f;
        draw.addLine(x, y + 0.5f, x + w, y + 0.5f, ImGuiTheme.COL_BORDER, ui.m().hairline());
        draw.addLine(x + half - 0.5f, y, x + half - 0.5f, y + h, ImGuiTheme.COL_BORDER, ui.m().hairline());
        ImGui.setCursorScreenPos(x, y + 1f);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, ui.m().u(2), ui.m().u(2));
        ImGui.beginChild("##picker-list", half - 1f, h - 1f, ImGuiChildFlags.AlwaysUseWindowPadding, 0);
        Optional<PickerRow> row = renderList(visible);
        ImGui.endChild();
        ImGui.popStyleVar();
        Optional<PickerRow> detailed = highlightedRow(visible);
        if (detailed.isPresent()) {
            ImGui.setCursorScreenPos(x + half, y + 1f);
            ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, ui.m().u(4), ui.m().u(4));
            ImGui.beginChild("##picker-details", half, h - 1f, ImGuiChildFlags.AlwaysUseWindowPadding, 0);
            ImGui.popStyleVar();
            renderDetails(detailed.get());
            ImGui.endChild();
        }
        return row;
    }

    private Optional<PickerRow> renderList(List<PickerRow> visible) {
        boolean subsSection = renderSubscriptionsHeader(visible);
        if (visible.isEmpty()) {
            if (!subsSection) {
                renderNoMatch();
            }
            return Optional.empty();
        }
        Optional<PickerRow> pressedRow = Optional.empty();
        String localGroup = null;
        for (int i = 0; i < visible.size(); i++) {
            PickerRow row = visible.get(i);
            switch (row) {
                case PickerRow.Local local -> {
                    String label = local.entry().info().categoryLabel();
                    if (ALL.equals(category) && !label.equals(localGroup)) {
                        localGroup = label;
                        groupHeader(localGroup, i == 0 && !subsSection);
                    }
                }
                case PickerRow.Subscribed ignored -> { }
            }
            if (row(i, row)) {
                pressedRow = Optional.of(row);
            }
        }
        return pressedRow;
    }

    /**
     * Draws the "Your subscriptions" heading and its note, when the group has
     * something to say here. Returns whether it drew anything.
     */
    private boolean renderSubscriptionsHeader(List<PickerRow> visible) {
        if (!showsSubscriptions() || group.isHidden()) {
            return false;
        }
        boolean hasRows = !visible.isEmpty() && visible.get(0).isSubscription();
        Optional<SubscriptionRows.Note> note = SubscriptionRows.noteFor(group);
        boolean searching = !query.get().isBlank();
        if (!hasRows && (searching || note.isEmpty())) {
            return false;
        }
        groupHeader(SubscriptionRows.GROUP_LABEL, true);
        note.ifPresent(this::noteLine);
        return true;
    }

    private void noteLine(SubscriptionRows.Note note) {
        ImGuiTheme.Metrics m = ui.m();
        float x = ImGui.getCursorScreenPosX() + m.u(2);
        float y = ImGui.getCursorScreenPosY();
        float w = ImGui.getContentRegionAvailX() - m.u(2) * 2f;
        float h = subscriptionRows.note(ImGui.getWindowDrawList(), note, x, y, w);
        ImGui.dummy(1f, h + m.u(1) - ImGui.getStyle().getItemSpacingY());
    }

    private void groupHeader(String label, boolean first) {
        ImGuiTheme.Metrics m = ui.m();
        float top = first ? m.u(1) : m.u(3);
        ImFont font = ui.fonts().captionMedium();
        float x = ImGui.getCursorScreenPosX() + m.u(2);
        float y = ImGui.getCursorScreenPosY() + top;
        ui.text(ImGui.getWindowDrawList(), font, x, y, ImGuiTheme.COL_FG3, label.toUpperCase(Locale.ROOT));
        ImGui.dummy(1f, top + font.getFontSize() + m.u(2) - ImGui.getStyle().getItemSpacingY());
    }

    /** One row, which a press highlights; returns true in the frame it is pressed. */
    private boolean row(int index, PickerRow pickerRow) {
        ImGuiTheme.Metrics m = ui.m();
        float tile = ui.fonts().body().getFontSize() * ROW_TILE_EM;
        float w = ImGui.getContentRegionAvailX();
        float h = tile + m.u(2) * 2f;
        float x = ImGui.getCursorScreenPosX();
        float y = ImGui.getCursorScreenPosY();
        ImGui.invisibleButton("##row" + index, w, h);
        boolean clicked = ImGui.isItemClicked();
        boolean on = index == highlighted;
        if (clicked) {
            highlighted = index;
            chosen = Optional.of(pickerRow);
        }
        if (on && scrollToHighlight) {
            ImGui.setScrollHereY();
            scrollToHighlight = false;
        }
        float t = ui.motion().step("prow:" + index, ImGui.isItemHovered() ? 1f : 0f, 1f / ImGuiTheme.DURATION_FAST_S);
        ImDrawList draw = ImGui.getWindowDrawList();
        paintRowBackground(draw, x, y, w, h, on, t);
        switch (pickerRow) {
            case PickerRow.Local local -> paintRow(draw, local.entry().info(), x, y, w, h, tile, on);
            case PickerRow.Subscribed sub -> subscriptionRows.paintRow(draw, sub.entry(), x, y, w, h, tile, on);
        }
        return clicked;
    }

    private void paintRowBackground(ImDrawList draw, float x, float y, float w, float h, boolean on, float hoverT) {
        ImGuiTheme.Metrics m = ui.m();
        if (on) {
            draw.addRectFilled(x, y, x + w, y + h, ImGuiTheme.COL_BG, m.radius());
            draw.addRect(x + 0.5f, y + 0.5f, x + w - 0.5f, y + h - 0.5f, ImGuiTheme.COL_BORDER, m.radius());
        } else if (hoverT > 0.01f) {
            draw.addRectFilled(x, y, x + w, y + h, Controls.scaleAlpha(ImGuiTheme.COL_SURFACE, hoverT), m.radius());
        }
    }

    private void paintRow(ImDrawList draw, ScriptInfo s, float x, float y, float w, float h, float tile,
                          boolean on) {
        ImGuiTheme.Metrics m = ui.m();
        String icon = CategoryStyle.of(s.category()).icon();
        ui.iconTile(draw, x + m.u(2), y + m.u(2), tile, icon, on ? ImGuiTheme.COL_ACCENT : ImGuiTheme.COL_FG2,
                on ? ImGuiTheme.COL_ACCENT_SOFT : ImGuiTheme.COL_ELEVATED);
        float tx = x + m.u(2) + tile + m.u(3);
        float tw = x + w - m.u(2) - tx;
        ImFont name = ui.fonts().smallMedium();
        ImFont meta = ui.fonts().caption();
        float textH = name.getFontSize() * LINE + meta.getFontSize() * LINE;
        float ty = y + (h - textH) * 0.5f;
        ui.text(draw, name, tx, ty, ImGuiTheme.COL_FG, ui.ellipsize(name, s.name(), tw));
        String sub = (s.author().isBlank() ? "" : s.author() + " · ") + "v" + s.version();
        ui.text(draw, meta, tx, ty + name.getFontSize() * LINE, ImGuiTheme.COL_FG2, ui.ellipsize(meta, sub, tw));
    }

    private void renderNoMatch() {
        ImGuiTheme.Metrics m = ui.m();
        ImDrawList draw = ImGui.getWindowDrawList();
        float cx = ImGui.getCursorScreenPosX() + ImGui.getContentRegionAvailX() * 0.5f;
        float y = ImGui.getCursorScreenPosY() + m.u(6);
        ImFont font = ui.fonts().small();
        String first = catalog.isEmpty() && group.entries().isEmpty()
                ? "No scripts installed yet." : "No scripts match “" + query.get() + "”.";
        ui.text(draw, font, cx - ui.width(font, first) * 0.5f, y, ImGuiTheme.COL_FG2, first);
        String second = "Installed scripts live in scripts/.";
        ui.text(draw, font, cx - ui.width(font, second) * 0.5f, y + font.getFontSize() * LINE,
                ImGuiTheme.COL_FG2, second);
    }

    private void renderDetails(PickerRow row) {
        switch (row) {
            case PickerRow.Local local -> renderDetails(local.entry().info());
            case PickerRow.Subscribed sub -> renderSubscriptionDetails(sub.entry());
        }
    }

    private void renderSubscriptionDetails(SubscriptionEntry s) {
        float left = ImGui.getCursorScreenPosX();
        float top = ImGui.getCursorScreenPosY();
        float inner = ImGui.getContentRegionAvailX();
        float tile = ui.fonts().body().getFontSize() * DETAIL_TILE_EM;
        float bottom = subscriptionRows.details(ImGui.getWindowDrawList(), s, account, left, top, inner, tile);
        ImGui.setCursorScreenPos(left, top);
        ImGui.dummy(inner, bottom - top);
    }

    /**
     * The highlighted script's details, laid out top-down in a scrolling child so a
     * short window scrolls rather than overlapping rows. The review checkbox sits at
     * the bottom when there is room, and right after the details when there is not.
     */
    private void renderDetails(ScriptInfo s) {
        ImGuiTheme.Metrics m = ui.m();
        ImDrawList draw = ImGui.getWindowDrawList();
        float left = ImGui.getCursorScreenPosX();
        float top = ImGui.getCursorScreenPosY();
        float inner = ImGui.getContentRegionAvailX();
        float cy = top;
        float tile = ui.fonts().body().getFontSize() * DETAIL_TILE_EM;
        ui.iconTile(draw, left, cy, tile, CategoryStyle.of(s.category()).icon(), ImGuiTheme.COL_ACCENT,
                ImGuiTheme.COL_ACCENT_SOFT);
        cy += tile + m.u(3);
        ImFont title = ui.fonts().bodyMedium();
        ui.text(draw, title, left, cy, ImGuiTheme.COL_FG, ui.ellipsize(title, s.name(), inner));
        cy += title.getFontSize() * LINE + m.u(3);
        ImFont small = ui.fonts().small();
        float descW = Math.min(inner, ui.width(small, "0") * DESC_CH);
        for (String line : ui.wrap(small, s.description().isBlank() ? "No description." : s.description(), descW)) {
            ui.text(draw, small, left, cy, ImGuiTheme.COL_FG2, line);
            cy += small.getFontSize() * LINE;
        }
        cy = KeyValueList.draw(ui, draw, facts(s), left, cy + m.u(3));
        if (s.settingsCount() > 0) {
            float bottom = ImGui.getWindowPosY() + ImGui.getWindowHeight() - m.u(4) - m.controlHeight();
            float checkY = Math.max(cy + m.u(3), bottom);
            renderReviewCheck(left, checkY, inner);
            cy = checkY + m.controlHeight();
        }
        ImGui.setCursorScreenPos(left, top);
        ImGui.dummy(inner, cy - top);
    }

    private static List<KeyValueList.Row> facts(ScriptInfo s) {
        return List.of(
                new KeyValueList.Row("Author", s.author().isBlank() ? "—" : s.author()),
                new KeyValueList.Row("Version", s.version()),
                new KeyValueList.Row("Category", s.categoryLabel()),
                new KeyValueList.Row("Settings", s.settingsCount() > 0 ? s.settingsCount() + " fields" : "none"),
                new KeyValueList.Row("Custom UI", s.hasCustomUi() ? "yes" : "no"));
    }

    private void renderReviewCheck(float x, float y, float w) {
        ImGuiTheme.Metrics m = ui.m();
        float h = m.controlHeight();
        ImGui.setCursorScreenPos(x, y);
        if (ImGui.invisibleButton("##review", w, h)) {
            review = !review;
        }
        boolean isHovered = ImGui.isItemHovered();
        ImDrawList draw = ImGui.getWindowDrawList();
        float box = ui.tickBoxSize();
        Controls.paintTickBox(draw, x, y + (h - box) * 0.5f, box, review, isHovered, 1f, Controls.TickColors.ACCENT);
        ui.textCentredY(draw, ui.fonts().small(), x + box + m.u(2), y, h, ImGuiTheme.COL_FG,
                "Review settings after starting");
    }

    // ── Footer ─────────────────────────────────────────────────────────────

    /** The primary button's face: what Start will do for the highlighted row. */
    private record StartFace(String icon, String label, boolean enabled) {}

    private static StartFace startFace(Optional<PickerRow> current) {
        if (current.isEmpty()) {
            return new StartFace(Icons.PLAY, "Start", false);
        }
        return switch (current.get()) {
            case PickerRow.Local ignored -> new StartFace(Icons.PLAY, "Start", true);
            case PickerRow.Subscribed sub -> switch (sub.entry().state()) {
                case SubscriptionState.Installed ignored -> new StartFace(Icons.PLAY, "Start", true);
                case SubscriptionState.UpdateAvailable ignored -> new StartFace(Icons.PLAY, "Start", true);
                case SubscriptionState.NotInstalled ignored -> new StartFace(Icons.DOWNLOAD, "Install & start", true);
                case SubscriptionState.Failed ignored -> new StartFace(Icons.DOWNLOAD, "Install & start", true);
                case SubscriptionState.Installing ignored -> new StartFace(Icons.DOWNLOAD, "Installing…", false);
            };
        };
    }

    private boolean renderFooter(Optional<PickerRow> current, float x, float y, float w) {
        ImGuiTheme.Metrics m = ui.m();
        ImDrawList draw = ImGui.getWindowDrawList();
        draw.addLine(x, y + 0.5f, x + w, y + 0.5f, ImGuiTheme.COL_BORDER, m.hairline());
        float rowY = y + m.u(3);
        float rowH = m.controlHeight();
        float kx = x + m.u(4);
        kx = keyHint(draw, kx, rowY, rowH, "↑↓", "move");
        kx = keyHint(draw, kx, rowY, rowH, "Enter", "start");
        keyHint(draw, kx, rowY, rowH, "Esc", "close");
        StartFace face = startFace(current);
        float startW = ui.buttonWidth(face.icon(), face.label(), Tone.PRIMARY);
        float cancelW = ui.buttonWidth(null, "Cancel", Tone.GHOST);
        float bx = x + w - m.u(4) - startW - m.u(2) - cancelW;
        ImGui.setCursorScreenPos(bx, rowY);
        if (ui.button("##picker-cancel", null, "Cancel", Tone.GHOST, true)) {
            open = false;
        }
        ImGui.setCursorScreenPos(bx + cancelW + m.u(2), rowY);
        return ui.button("##picker-start", face.icon(), face.label(), Tone.PRIMARY, face.enabled());
    }

    private float keyHint(ImDrawList draw, float x, float y, float h, String key, String label) {
        ImGuiTheme.Metrics m = ui.m();
        float kh = ui.kbdHeight();
        ui.kbd(draw, x, y + (h - kh) * 0.5f, key);
        float lx = x + ui.kbdWidth(key) + m.u(1.25f);
        ui.textCentredY(draw, ui.fonts().caption(), lx, y, h, ImGuiTheme.COL_FG2, label);
        return lx + ui.width(ui.fonts().caption(), label) + m.u(3);
    }
}
