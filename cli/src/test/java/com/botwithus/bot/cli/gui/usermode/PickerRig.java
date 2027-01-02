package com.botwithus.bot.cli.gui.usermode;

import com.botwithus.bot.api.ScriptCategory;
import com.botwithus.bot.cli.events.ClientKey;
import com.botwithus.bot.cli.gui.Controls.Tone;
import com.botwithus.bot.cli.gui.HeadlessUi;
import com.botwithus.bot.cli.gui.Icons;
import com.botwithus.bot.cli.gui.ImGuiTheme;
import com.botwithus.bot.cli.gui.usermode.ScriptPickerPopup.Pick;
import com.botwithus.bot.cli.gui.usermode.board.ClientState;
import com.botwithus.bot.cli.gui.usermode.board.ClientView;
import com.botwithus.bot.cli.gui.usermode.board.PriceBadge;
import com.botwithus.bot.cli.gui.usermode.board.ResumeSwitch;
import com.botwithus.bot.cli.gui.usermode.board.ScriptEntry;
import com.botwithus.bot.cli.gui.usermode.board.ScriptInfo;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionEntry;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionGroup;
import com.botwithus.bot.cli.gui.usermode.board.SubscriptionState;

import imgui.ImDrawData;
import imgui.ImGui;
import imgui.flag.ImGuiKey;
import imgui.flag.ImGuiMouseButton;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.stream.Stream;

/**
 * The real script picker, drawn without a window and driven by real input events.
 *
 * <p>Rows are found by asking the picker: a slow click and then Enter starts the row
 * under the pointer. So a row's place is never assumed, and every test that uses one
 * has already seen the clicks reach it.</p>
 */
final class PickerRig implements AutoCloseable {

    static final ClientKey CLIENT = ClientKey.account("00000000000000000000000000000001");

    private static final ClientView VIEW = new ClientView(CLIENT, Optional.of("BotWithUs_1"), Optional.of("Acc"),
            OptionalInt.empty(), new ClientState.Connected(Duration.ZERO, OptionalDouble.empty()), List.of(),
            new ResumeSwitch.Available(false));

    /** The picker's size and its search box's height, in font sizes, as it lays itself out. */
    private static final float WIDTH_EM = 45.33f;
    private static final float HEIGHT_EM = 31.33f;
    private static final float SEARCH_EM = 2.4f;
    private static final float TILE_EM = 1.867f;
    /** Where a vertex keeps its colour, after its position and its texture coordinates. */
    private static final int VERTEX_COLOUR = 4 * Float.BYTES;
    static final int NO_ROW = -1;
    private static final float HALF = 0.5f;
    private static final float LIST_MIDDLE = 0.25f;
    private static final float SCAN_PX = 8f;
    private static final int NOTCHES_TO_END = 10;
    /** Well inside a row, measured from its top edge. */
    private static final float INSIDE_ROW_PX = 12f;

    private final HeadlessUi screen = new HeadlessUi(controls -> this::draw);
    private final PickerMouse mouse = new PickerMouse(this::drawUnlessQueueing);
    private final ScriptPickerPopup picker = new ScriptPickerPopup(screen.ui());
    private final List<Pick> picks = new ArrayList<>();
    private final List<ScriptEntry> scripts;
    private SubscriptionGroup group;
    private boolean isQueueing;

    PickerRig(List<ScriptEntry> scripts, SubscriptionGroup group) {
        this.scripts = scripts;
        this.group = group;
        screen.frame();
    }

    static ScriptEntry script(int key, String name) {
        return script(key, name, ScriptCategory.UNCATEGORIZED, 0);
    }

    static ScriptEntry script(int key, String name, ScriptCategory category, int settings) {
        return new ScriptEntry(key, new ScriptInfo(name, "", "1.0", category, "", settings, false));
    }

    static SubscriptionEntry subscription(String id, String name, SubscriptionState state) {
        return new SubscriptionEntry(id, name, "", "1.0", "", PriceBadge.NONE, state, OptionalInt.empty(), "");
    }

    /** An installed subscription, whose local copy is the script {@code localKey} of the same name. */
    static SubscriptionEntry installedCopy(String id, String name, int localKey) {
        return installedCopy(id, name, localKey, name);
    }

    /** An installed subscription, whose local copy is the script {@code localKey}, named {@code localName}. */
    static SubscriptionEntry installedCopy(String id, String name, int localKey, String localName) {
        return new SubscriptionEntry(id, name, "", "1.0", "", PriceBadge.NONE, new SubscriptionState.Installed(),
                OptionalInt.of(localKey), localName);
    }

    static SubscriptionGroup listed(SubscriptionEntry... entries) {
        return new SubscriptionGroup.Listed(List.of(entries), false);
    }

    /** How the tests name a row: by what identifies it, never by its place or its name. */
    static String script(int key) {
        return "script " + key;
    }

    static String subscription(String id) {
        return "subscription " + id;
    }

    private void draw() {
        mouse.watch();
        picker.render(client -> group).ifPresent(picks::add);
    }

    private void drawUnlessQueueing() {
        if (!isQueueing) {
            screen.frame();
        }
    }

    /** Sends the mouse moves, clicks and text of {@code input} without drawing: they all wait for the next one. */
    void queue(Runnable input) {
        isQueueing = true;
        input.run();
        isQueueing = false;
    }

    /** Opens the picker as a page's button does; it is drawn from the next frame on. */
    void open() {
        picker.open(VIEW, scripts);
    }

    /** Opens the picker afresh, with no click near enough in time to count towards a double click. */
    void openAfterWait() {
        mouse.waitOutDoubleClick();
        open();
        screen.frame();
        screen.frame();
    }

    /** Changes the subscriptions from the next frame on, as the board may at any time. */
    void show(SubscriptionGroup next) {
        group = next;
    }

    /** Changes the search text, which the picker reads afresh in every frame. */
    void search(String text) {
        picker.search(text);
    }

    boolean isOpen() {
        return picker.isOpen();
    }

    PickerMouse mouse() {
        return mouse;
    }

    /** What has started, in order. */
    List<String> started() {
        return picks.stream().map(PickerRig::name).toList();
    }

    List<Pick> picks() {
        return List.copyOf(picks);
    }

    private static String name(Pick pick) {
        return switch (pick.row()) {
            case PickerRow.Local local -> script(local.entry().key());
            case PickerRow.Subscribed sub -> subscription(sub.entry().id());
        };
    }

    void key(int key) {
        keysInOneFrame(key);
    }

    /** Presses {@code keys} in one frame, in that order, and releases them in the next. */
    void keysInOneFrame(int... keys) {
        for (int key : keys) {
            ImGui.getIO().addKeyEvent(key, true);
        }
        screen.frame();
        for (int key : keys) {
            ImGui.getIO().addKeyEvent(key, false);
        }
        screen.frame();
    }

    /** Presses {@code key} without releasing it. */
    void press(int key) {
        ImGui.getIO().addKeyEvent(key, true);
        screen.frame();
    }

    void release(int key) {
        ImGui.getIO().addKeyEvent(key, false);
        screen.frame();
    }

    void frames(int count) {
        for (int i = 0; i < count; i++) {
            screen.frame();
        }
    }

    void type(String text) {
        ImGui.getIO().addInputCharactersUTF8(text);
        drawUnlessQueueing();
        drawUnlessQueueing();
    }

    /**
     * Which row the last frame drew as highlighted, counted from the top of the list, or
     * {@link #NO_ROW}. Read from the drawing: each row has a tile, of another colour when highlighted.
     */
    int drawnHighlight() {
        float tile = fontSize() * TILE_EM;
        float x = left() + m().u(2) + m().u(2);
        List<Float> highlighted = drawnAt(x, tile, ImGuiTheme.COL_ACCENT_SOFT);
        List<Float> tops = new ArrayList<>();
        Stream.concat(drawnAt(x, tile, ImGuiTheme.COL_ELEVATED).stream(), highlighted.stream()).sorted()
                .filter(y -> tops.isEmpty() || y > tops.getLast() + tile + 1f)
                .forEach(tops::add);
        return highlighted.isEmpty() ? NO_ROW : tops.indexOf(Collections.min(highlighted));
    }

    /** Whether the last frame drew a local script's details: they begin with a tile of the highlight's colour. */
    boolean isLocalDetailDrawn() {
        return !drawnAt(left() + width() * HALF + m().u(4), fontSize() * TILE_EM, ImGuiTheme.COL_ACCENT_SOFT).isEmpty();
    }

    /** The heights at which something of {@code colour} was drawn in the column of tiles. */
    private List<Float> drawnAt(float x, float tile, int colour) {
        List<Float> found = new ArrayList<>();
        ImDrawData data = ImGui.getDrawData();
        for (int list = 0; list < data.getCmdListsCount(); list++) {
            ByteBuffer vertices = data.getCmdListVtxBufferData(list).order(ByteOrder.nativeOrder());
            int size = ImDrawData.sizeOfImDrawVert();
            for (int at = vertices.position(); at + size <= vertices.limit(); at += size) {
                boolean isInColumn = Math.abs(vertices.getFloat(at) - x - tile * HALF) <= tile * HALF + 1f;
                if (isInColumn && vertices.getInt(at + VERTEX_COLOUR) == colour) {
                    found.add(vertices.getFloat(at + Float.BYTES));
                }
            }
        }
        return found;
    }

    // ── Where things are ───────────────────────────────────────────────────

    /** Points at the script list at height {@code y}. */
    void toList(float y) {
        mouse.to(left() + width() * LIST_MIDDLE, y);
    }

    void toRow(String row) {
        toList(topOf(row) + INSIDE_ROW_PX);
    }

    /** The y of the first pixel of {@code row} in a freshly opened picker. Leaves the picker closed. */
    float topOf(String row) {
        float y = listTop() + 1f;
        while (!isOn(row, y)) {
            y += SCAN_PX;
            if (y > footerTop()) {
                throw new AssertionError("no row " + row);
            }
        }
        while (isOn(row, y - 1f)) {
            y--;
        }
        return y;
    }

    /** The y of the last pixel of {@code row}, which lies just above {@code y}. */
    float lastOf(String row, float y) {
        float last = y - 1f;
        while (!isOn(row, last)) {
            last--;
            if (last < listTop()) {
                throw new AssertionError("no row " + row + " above " + y);
            }
        }
        return last;
    }

    /** Whether a click at {@code y} takes the highlight to {@code row} wherever the highlight was. */
    private boolean isOn(String row, float y) {
        return startedByClickAndEnter(0, y).equals(List.of(row))
                && startedByClickAndEnter(Integer.MAX_VALUE, y).equals(List.of(row));
    }

    private List<String> startedByClickAndEnter(int highlighted, float y) {
        openAfterWait();
        picker.highlight(highlighted);
        toList(y);
        mouse.click();
        key(ImGuiKey.Enter);
        if (isOpen()) {
            key(ImGuiKey.Escape);
        }
        List<String> result = started();
        mouse.waitOutDoubleClick();
        picks.clear();
        mouse.forgetDoubleClicks();
        return result;
    }

    void toSearchBox() {
        mouse.to(left() + width() * HALF,
                top() + m().u(4) + m().controlHeight() + m().u(3) + m().controlHeight() * HALF);
    }

    /** Points into the search box, right after the text {@code before}, which the box begins with. */
    void toSearchText(String before) {
        float icon = screen.ui().width(screen.ui().fonts().caption(), Icons.SEARCH);
        float text = left() + m().u(4) + m().u(3) + icon + m().u(2);
        mouse.to(text + screen.ui().width(screen.ui().fonts().small(), before),
                listTop() - m().u(3) * 2f - m().controlSmallHeight() - fontSize() * SEARCH_EM * HALF);
    }

    /** Points at the category pill {@code label}, which follows the pills {@code before} it. */
    void toPill(String label, String... before) {
        float x = left() + m().u(4);
        for (String earlier : before) {
            x += pillWidth(earlier) + m().u(1.5f);
        }
        mouse.to(x + pillWidth(label) * HALF, listTop() - m().u(3) - m().controlSmallHeight() * HALF);
    }

    /** Which of the first category pills, {@code labels}, the last frame drew as the chosen one; empty for none. */
    String chosenPill(String... labels) {
        float bottom = listTop() - m().u(3);
        float top = bottom - m().controlSmallHeight();
        float x = left() + m().u(4);
        for (String label : labels) {
            // Only the left edge of the pill: its text has a colour of its own.
            if (drawnAt(x, m().u(1), ImGuiTheme.COL_FG).stream().anyMatch(y -> y >= top && y <= bottom)) {
                return label;
            }
            x += pillWidth(label) + m().u(1.5f);
        }
        return "";
    }

    private float pillWidth(String label) {
        return screen.ui().width(screen.ui().fonts().captionMedium(), label) + m().u(2.5f) * 2f;
    }

    /** Scrolls the details to their end and points at "Review settings after starting" there. */
    void toReview() {
        mouse.to(left() + width() * (HALF + LIST_MIDDLE),
                footerTop() - m().u(4) - m().controlHeight() * HALF);
        mouse.wheelDown(NOTCHES_TO_END);
    }

    void toStartButton() {
        mouse.to(left() + width() - m().u(4) - m().controlHeight() * HALF,
                footerTop() + m().u(3) + m().controlHeight() * HALF);
    }

    void toCancelButton() {
        float start = screen.ui().buttonWidth(Icons.PLAY, "Start", Tone.PRIMARY);
        mouse.to(left() + width() - m().u(4) - start - m().u(2) - m().controlHeight() * HALF,
                footerTop() + m().u(3) + m().controlHeight() * HALF);
    }

    void toCloseButton() {
        mouse.to(left() + width() - m().u(4) - m().controlHeight() * HALF, titleMiddle());
    }

    /** Points at the empty space between the title and the close button. */
    void toTitleBar() {
        mouse.to(left() + width() * (HALF + LIST_MIDDLE), titleMiddle());
    }

    private float titleMiddle() {
        return top() + m().u(4) + m().controlHeight() * HALF;
    }

    /** Points at the details of the highlighted script at height {@code y}. */
    void toDetails(float y) {
        mouse.to(left() + width() * (HALF + LIST_MIDDLE), y);
    }

    /** Points at the left edge of the script list, which is left of the search text, at height {@code y}. */
    void toListEdge(float y) {
        mouse.to(left() + m().u(4), y);
    }

    /** Points at the scrollbar of the script list, {@code down} pixels below its top end. */
    void toListScrollbar(float down) {
        toScrollbar(left() + width() * HALF - 1f, down);
    }

    /** Points at the scrollbar of the details, {@code down} pixels below its top end. */
    void toDetailsScrollbar(float down) {
        toScrollbar(left() + width(), down);
    }

    private void toScrollbar(float right, float down) {
        mouse.to(right - ImGui.getStyle().getScrollbarSize() * HALF, listTop() + INSIDE_ROW_PX + down);
    }

    /** Points at the page beside the picker. */
    void toOutside() {
        mouse.to(left() + width() + left() * HALF, listTop());
    }

    float listTop() {
        return top() + m().u(4) + m().controlHeight() + m().u(3) + fontSize() * SEARCH_EM + m().u(3)
                + m().controlSmallHeight() + m().u(3);
    }

    private float footerTop() {
        return top() + fontSize() * HEIGHT_EM - m().u(3) * 2f - m().controlHeight();
    }

    private float left() {
        return (ImGui.getIO().getDisplaySizeX() - width()) * HALF;
    }

    private float top() {
        return (ImGui.getIO().getDisplaySizeY() - fontSize() * HEIGHT_EM) * HALF;
    }

    private float width() {
        return fontSize() * WIDTH_EM;
    }

    private float fontSize() {
        return screen.ui().fonts().body().getFontSize();
    }

    private ImGuiTheme.Metrics m() {
        return screen.ui().m();
    }

    void doubleClick() {
        mouse.click(ImGuiMouseButton.Left);
        mouse.click(ImGuiMouseButton.Left);
    }

    @Override
    public void close() {
        screen.close();
    }
}
