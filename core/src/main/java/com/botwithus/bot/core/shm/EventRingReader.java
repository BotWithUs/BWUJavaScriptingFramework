package com.botwithus.bot.core.shm;

import com.botwithus.bot.api.event.ActionExecutedEvent;
import com.botwithus.bot.api.event.BreakEndedEvent;
import com.botwithus.bot.api.event.BreakStartedEvent;
import com.botwithus.bot.api.event.ChatMessageEvent;
import com.botwithus.bot.api.event.GameEvent;
import com.botwithus.bot.api.event.HeadbarEvent;
import com.botwithus.bot.api.event.HitmarkEvent;
import com.botwithus.bot.api.event.KeyInputEvent;
import com.botwithus.bot.api.event.LoginStateChangeEvent;
import com.botwithus.bot.api.event.ObjVarChangeEvent;
import com.botwithus.bot.api.event.RadioGroupSelectEvent;
import com.botwithus.bot.api.event.SpotAnimEvent;
import com.botwithus.bot.api.event.TickEvent;
import com.botwithus.bot.api.event.VarChangeEvent;
import com.botwithus.bot.api.event.VarbitChangeEvent;
import com.botwithus.bot.api.event.VarcChangeEvent;
import com.botwithus.bot.api.event.WalkArrivedEvent;
import com.botwithus.bot.api.event.WalkCancelledEvent;
import com.botwithus.bot.api.event.WalkFailedEvent;
import com.botwithus.bot.api.model.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Lock-free single-consumer view of the producer's event ring. The producer
 * (NXTLibrary's main-thread tick detour) claims slots via
 * {@code InterlockedIncrement64} on {@code head} and commits via
 * {@code InterlockedExchange64} on {@code slot.seq}. We pull-poll: track
 * the next-expected sequence number, race the writer at the slot-seq
 * boundary, and bail without consuming if we caught it mid-write.
 *
 * <p>Drop detection: when our expected seq is behind the slot's committed
 * seq, the writer wrapped past us. We skip ahead, count the missed events,
 * and surface the count via {@link #droppedCount()} for diagnostics. The
 * underlying ring also maintains a coarse {@code droppedCount} field the
 * writer increments — accessible via {@link #writerSideDroppedCount()}.</p>
 *
 * <p>Each {@link #poll} call drains everything currently visible at
 * {@code head} and returns a count. Typical use: schedule on a 10–50 ms
 * poll loop or piggy-back on the bot's main tick. At 60 Hz publish and
 * 1024 slots, a reader has ~17 s of slack before the writer can wrap.</p>
 */
public final class EventRingReader {

    private static final Logger log = LoggerFactory.getLogger(EventRingReader.class);

    private final MemorySegment ring;
    private final int slotMask;
    // Where an action-refused event goes: it is not a GameEvent, so it never
    // reaches the poll consumer (see ActionRefusal).
    private final Consumer<ActionRefusal> refusals;

    private long nextSeq;         // next sequence we expect to see
    private long droppedCount;    // sum over the lifetime of this reader

    /**
     * @param region the open shared region. Reader is bound to its
     *               underlying ring segment — the segment's lifetime must
     *               outlive every {@link #poll} call.
     * @param fromHead if true, start consuming from the current head (skip
     *                 backlog); if false, replay everything still in the
     *                 ring (oldest visible event onward). Production code
     *                 should pass {@code true} — the backlog is meaningless
     *                 when the reader attaches mid-session.
     */
    public EventRingReader(SharedRegion region, boolean fromHead) {
        this(region.ring(), fromHead, refusal -> { });
    }

    /**
     * As {@link #EventRingReader(SharedRegion, boolean)}, also decoding action-refused events
     * into {@code refusals}, called on the polling thread.
     */
    public EventRingReader(SharedRegion region, boolean fromHead,
                           Consumer<ActionRefusal> refusals) {
        this(region.ring(), fromHead, refusals);
    }

    // Package-private seam so EventRingGeometryTest can supply a fabricated ring
    // segment with crafted slotCount/slotMask/head without a live mapping.
    EventRingReader(MemorySegment ring, boolean fromHead) {
        this(ring, fromHead, refusal -> { });
    }

    EventRingReader(MemorySegment ring, boolean fromHead, Consumer<ActionRefusal> refusals) {
        this.ring = ring;
        this.refusals = Objects.requireNonNull(refusals, "refusals");
        int slotCount = ring.get(ValueLayout.JAVA_INT, Layout.RING_SLOTCOUNT_OFFSET);
        int sm = ring.get(ValueLayout.JAVA_INT, Layout.RING_SLOTMASK_OFFSET);
        // Validate the producer-published ring geometry against the constants
        // this host was compiled with. An out-of-range mask would drive the
        // slot offset in poll() outside the ring slice (Panama bounds-checks
        // and throws every poll → permanently dead event stream), or — if
        // crafted to stay in bounds — read the wrong slot. The mask must be a
        // full power-of-two-minus-one matching the compiled ring size. Fail
        // loud at bind time rather than on every poll. (See also the slotCount-1
        // overflow this avoids in the fromHead=false branch below.)
        if (slotCount != Layout.EVENT_RING_SLOTS || sm != slotCount - 1 || sm <= 0) {
            throw new SharedMemoryException(
                    "Bad event-ring geometry: slotCount=" + slotCount + " slotMask=" + sm
                            + " (consumer expects slotCount=" + Layout.EVENT_RING_SLOTS
                            + ", slotMask=" + (Layout.EVENT_RING_SLOTS - 1) + ")");
        }
        this.slotMask = sm;
        long head = ring.get(ValueLayout.JAVA_LONG, Layout.RING_HEAD_OFFSET);
        if (fromHead) {
            this.nextSeq = head;
        } else {
            // The writer wraps every slotCount events; the oldest still-
            // readable event is at head - slotCount (clamped to 0).
            this.nextSeq = Math.max(0L, head - slotCount);
        }
    }

    /** Reads {@code droppedCount} from the ring header (writer-side counter). */
    public int writerSideDroppedCount() {
        return ring.get(ValueLayout.JAVA_INT, Layout.RING_DROPPEDCOUNT_OFFSET);
    }

    /** Total events this reader skipped due to writer-side overrun. */
    public long droppedCount() { return droppedCount; }

    /** Next sequence we'll attempt to read; advances each successful poll. */
    public long nextSeq() { return nextSeq; }

    /**
     * Pumps everything visible at {@code head}, decoding each event and
     * delivering it to {@code consumer}. Returns the number of events
     * delivered. Unknown event types are skipped silently (forward-compat
     * with future producer versions).
     */
    public int poll(Consumer<GameEvent> consumer) {
        // Acquire-load via volatile read of head — Panama JAVA_LONG load on
        // an aligned 8-byte address is sequentially consistent on x64.
        long head = ring.get(ValueLayout.JAVA_LONG, Layout.RING_HEAD_OFFSET);

        // Bound the drain per call: no more than slotCount un-dropped events
        // can be visible at once, so anything past [nextSeq, nextSeq+slots) was
        // already overwritten. This stops a producer that marches head far
        // ahead of us from pinning this thread (CPU DoS); count the skipped
        // span as drops. (slotMask was validated == slots-1 in the ctor.)
        long maxHead = nextSeq + Layout.EVENT_RING_SLOTS;
        if (head > maxHead) {
            droppedCount += head - maxHead;
            head = maxHead;
        }

        int delivered = 0;
        long seq = nextSeq;
        while (seq < head) {
            long slotOffset = Layout.RING_SLOTS_OFFSET
                    + ((seq & slotMask) * (long) Layout.EVENT_SLOT_SIZE);
            long slotSeq = ring.get(ValueLayout.JAVA_LONG, slotOffset + Layout.SLOT_SEQ_OFFSET);
            if (slotSeq == seq) {
                GameEvent ev = decodeSlot(slotOffset);
                if (ev != null) {
                    try {
                        consumer.accept(ev);
                        ++delivered;
                    } catch (RuntimeException re) {
                        // A buggy subscriber must not stall the consumer.
                        // Log and continue draining.
                        log.warn("event consumer threw; continuing drain", re);
                    }
                }
                ++seq;
            } else if (Long.compareUnsigned(slotSeq, seq) > 0) {
                // Writer wrapped past us. Skip to the slot's current seq
                // and keep going — anything strictly between [seq, slotSeq)
                // is permanently lost.
                long missed = slotSeq - seq;
                droppedCount += missed;
                log.warn("event ring overrun: missed {} events (lifetime drops: {})",
                        missed, droppedCount);
                seq = slotSeq;
            } else {
                // slotSeq < seq: producer claimed this slot but hasn't
                // committed yet. Bail and retry next poll — the seq we
                // wanted will eventually appear or be overwritten.
                break;
            }
        }
        nextSeq = seq;
        return delivered;
    }

    // ------------------------------------------------------------------
    // Body decoders. All offsets are relative to the slot start.
    // ------------------------------------------------------------------

    private GameEvent decodeSlot(long slotOffset) {
        int type    = ring.get(ValueLayout.JAVA_INT, slotOffset + Layout.SLOT_TYPE_OFFSET);
        int bodyLen = ring.get(ValueLayout.JAVA_INT, slotOffset + Layout.SLOT_BODYLEN_OFFSET);
        long bodyOff = slotOffset + Layout.SLOT_BODY_OFFSET;

        return switch (type) {
            case Layout.EVT_LOGIN_STATE_CHANGE -> decodeLoginStateChange(bodyOff, bodyLen);
            case Layout.EVT_TICK               -> decodeTick(bodyOff, bodyLen);
            case Layout.EVT_VAR_CHANGE         -> decodeVarChange(bodyOff, bodyLen);
            case Layout.EVT_VARBIT_CHANGE      -> decodeVarbitChange(bodyOff, bodyLen);
            case Layout.EVT_VARC_CHANGE        -> decodeVarcChange(bodyOff, bodyLen);
            case Layout.EVT_OBJ_VAR_CHANGE     -> decodeObjVarChange(bodyOff, bodyLen);
            case Layout.EVT_CHAT_MESSAGE       -> decodeChatMessage(bodyOff, bodyLen);
            case Layout.EVT_KEY_INPUT          -> decodeKeyInput(bodyOff, bodyLen);
            case Layout.EVT_ACTION_EXECUTED    -> decodeActionExecuted(bodyOff, bodyLen);
            case Layout.EVT_ACTION_REFUSED     -> publishActionRefused(bodyOff, bodyLen);
            case Layout.EVT_BREAK_STARTED      -> decodeBreakStarted(bodyOff, bodyLen);
            case Layout.EVT_BREAK_ENDED        -> new BreakEndedEvent();
            case Layout.EVT_WALK_ARRIVED       -> decodeWalk(bodyOff, bodyLen, /*outcome*/0);
            case Layout.EVT_WALK_CANCELLED     -> decodeWalk(bodyOff, bodyLen, /*outcome*/1);
            case Layout.EVT_WALK_FAILED        -> decodeWalk(bodyOff, bodyLen, /*outcome*/2);
            case Layout.EVT_RADIO_GROUP_SELECT -> decodeRadioGroupSelect(bodyOff, bodyLen);
            case Layout.EVT_SPOT_ANIM          -> decodeSpotAnim(bodyOff, bodyLen);
            case Layout.EVT_HITMARK            -> decodeHitmark(bodyOff, bodyLen);
            case Layout.EVT_HEADBAR            -> decodeHeadbar(bodyOff, bodyLen);
            default -> null;       // forward-compat: skip unknowns
        };
    }

    private LoginStateChangeEvent decodeLoginStateChange(long off, int len) {
        if (len < 8) {
            return null;
        }
        int oldState = ring.get(ValueLayout.JAVA_INT, off);
        int newState = ring.get(ValueLayout.JAVA_INT, off + 4);
        return new LoginStateChangeEvent(oldState, newState);
    }

    private TickEvent decodeTick(long off, int len) {
        if (len < 4) {
            return null;
        }
        int tick = ring.get(ValueLayout.JAVA_INT, off);
        return new TickEvent(tick);
    }

    private VarChangeEvent decodeVarChange(long off, int len) {
        if (len < 12) {
            return null;
        }
        int id    = ring.get(ValueLayout.JAVA_INT, off);
        int oldV  = ring.get(ValueLayout.JAVA_INT, off + 4);
        int newV  = ring.get(ValueLayout.JAVA_INT, off + 8);
        return new VarChangeEvent(id, oldV, newV);
    }

    private VarcChangeEvent decodeVarcChange(long off, int len) {
        if (len < 12) {
            return null;
        }
        int id    = ring.get(ValueLayout.JAVA_INT, off);
        int oldV  = ring.get(ValueLayout.JAVA_INT, off + 4);
        int newV  = ring.get(ValueLayout.JAVA_INT, off + 8);
        return new VarcChangeEvent(id, oldV, newV);
    }

    private VarbitChangeEvent decodeVarbitChange(long off, int len) {
        if (len < 12) {
            return null;
        }
        int id    = ring.get(ValueLayout.JAVA_INT, off);
        int oldV  = ring.get(ValueLayout.JAVA_INT, off + 4);
        int newV  = ring.get(ValueLayout.JAVA_INT, off + 8);
        return new VarbitChangeEvent(id, oldV, newV);
    }

    private ObjVarChangeEvent decodeObjVarChange(long off, int len) {
        // Body layout (ObjVarChangeBody): i32 invId, slot, varId, oldValue, newValue.
        if (len < 20) {
            return null;
        }
        int invId = ring.get(ValueLayout.JAVA_INT, off);
        int slot  = ring.get(ValueLayout.JAVA_INT, off + 4);
        int varId = ring.get(ValueLayout.JAVA_INT, off + 8);
        int oldV  = ring.get(ValueLayout.JAVA_INT, off + 12);
        int newV  = ring.get(ValueLayout.JAVA_INT, off + 16);
        return new ObjVarChangeEvent(invId, slot, varId, oldV, newV);
    }

    private ChatMessageEvent decodeChatMessage(long off, int len) {
        // Body layout: i32 msgType, u16 senderLen, u16 textLen, u8 buf[..].
        if (len < 8) {
            return null;
        }
        int msgType   = ring.get(ValueLayout.JAVA_INT,   off);
        int senderLen = ring.get(ValueLayout.JAVA_SHORT, off + 4) & 0xFFFF;
        int textLen   = ring.get(ValueLayout.JAVA_SHORT, off + 6) & 0xFFFF;
        long bufOff   = off + 8;
        int bufCap    = Layout.EVENT_BODY_MAX - 8;
        if (senderLen > bufCap) {
            senderLen = bufCap;
        }
        if (textLen   > bufCap - senderLen) {
            textLen = bufCap - senderLen;
        }

        String sender = readUtf8(bufOff, senderLen);
        String text   = readUtf8(bufOff + senderLen, textLen);
        // ChatMessage.index is wire-absent for now; pass 0. Player name is
        // null if the producer left the sender field empty (system msgs).
        return new ChatMessageEvent(new ChatMessage(
                0, msgType, text, sender.isEmpty() ? null : sender));
    }

    private KeyInputEvent decodeKeyInput(long off, int len) {
        if (len < Layout.KEY_INPUT_BODY_BYTES) {
            return null;
        }
        int key         = ring.get(ValueLayout.JAVA_INT, off + Layout.KEY_INPUT_KEY_OFFSET);
        boolean isAlt   = readFlagByte(off + Layout.KEY_INPUT_ALT_OFFSET);
        boolean isCtrl  = readFlagByte(off + Layout.KEY_INPUT_CTRL_OFFSET);
        boolean isShift = readFlagByte(off + Layout.KEY_INPUT_SHIFT_OFFSET);
        int flags = ring.get(ValueLayout.JAVA_BYTE, off + Layout.KEY_INPUT_FLAGS_OFFSET);
        return new KeyInputEvent(key, isAlt, isCtrl, isShift,
                (flags & Layout.KEY_FLAG_SYNTHETIC) != 0,
                (flags & Layout.KEY_FLAG_TEXT_INPUT_FOCUSED) != 0,
                (flags & Layout.KEY_FLAG_REPEAT) != 0);
    }

    private boolean readFlagByte(long off) {
        return ring.get(ValueLayout.JAVA_BYTE, off) != 0;
    }

    private ActionExecutedEvent decodeActionExecuted(long off, int len) {
        if (len < 16) {
            return null;
        }
        int actionId = ring.get(ValueLayout.JAVA_INT, off);
        int p1       = ring.get(ValueLayout.JAVA_INT, off + 4);
        int p2       = ring.get(ValueLayout.JAVA_INT, off + 8);
        int p3       = ring.get(ValueLayout.JAVA_INT, off + 12);
        return new ActionExecutedEvent(actionId, p1, p2, p3);
    }

    // Body layout (ActionRefusedBody): i32 actionId, param1, param2, param3,
    // u32 reason, anchorCase, heldMs. Handed to `refusals`, not the poll
    // consumer, so the switch gets null back and delivers nothing.
    private GameEvent publishActionRefused(long off, int len) {
        if (len < ActionRefusal.BODY_BYTES) {
            return null;
        }
        int actionId   = ring.get(ValueLayout.JAVA_INT, off);
        int p1         = ring.get(ValueLayout.JAVA_INT, off + 4);
        int p2         = ring.get(ValueLayout.JAVA_INT, off + 8);
        int p3         = ring.get(ValueLayout.JAVA_INT, off + 12);
        int reason     = ring.get(ValueLayout.JAVA_INT, off + 16);
        int anchorCase = ring.get(ValueLayout.JAVA_INT, off + 20);
        int heldMs     = ring.get(ValueLayout.JAVA_INT, off + 24);
        refusals.accept(new ActionRefusal(actionId, p1, p2, p3, reason, anchorCase, heldMs));
        return null;
    }

    private BreakStartedEvent decodeBreakStarted(long off, int len) {
        // Layout: i32 duration, u32 _pad, f64 fatigue, f64 risk. fatigue and risk are reserved:
        // the agent always sends 0.0 for both.
        if (len < 24) {
            return null;
        }
        int duration  = ring.get(ValueLayout.JAVA_INT,    off);
        double fatigue = ring.get(ValueLayout.JAVA_DOUBLE, off + 8);
        double risk    = ring.get(ValueLayout.JAVA_DOUBLE, off + 16);
        return new BreakStartedEvent(duration, fatigue, risk);
    }

    private RadioGroupSelectEvent decodeRadioGroupSelect(long off, int len) {
        // Body layout: i32 ifaceId, componentId, subId, value, opcode.
        if (len < 20) {
            return null;
        }
        int ifaceId = ring.get(ValueLayout.JAVA_INT, off);
        int compId  = ring.get(ValueLayout.JAVA_INT, off + 4);
        int subId   = ring.get(ValueLayout.JAVA_INT, off + 8);
        int value   = ring.get(ValueLayout.JAVA_INT, off + 12);
        int opcode  = ring.get(ValueLayout.JAVA_INT, off + 16);
        return new RadioGroupSelectEvent(ifaceId, compId, subId, value, opcode);
    }

    private SpotAnimEvent decodeSpotAnim(long off, int len) {
        // Body layout (SpotAnimBody): i32 targetServerIndex, i8 targetType,
        // u8[3] pad, i32 spotAnimId, i16 tileX, i16 tileY, i8 plane, u8[3] pad.
        if (len < 17) {
            return null;
        }
        int targetServerIndex = ring.get(ValueLayout.JAVA_INT,   off);
        int targetType        = ring.get(ValueLayout.JAVA_BYTE,  off + 4);
        int spotAnimId        = ring.get(ValueLayout.JAVA_INT,   off + 8);
        int tileX             = ring.get(ValueLayout.JAVA_SHORT, off + 12);
        int tileY             = ring.get(ValueLayout.JAVA_SHORT, off + 14);
        int plane             = ring.get(ValueLayout.JAVA_BYTE,  off + 16);
        return new SpotAnimEvent(targetServerIndex, targetType, spotAnimId,
                tileX, tileY, plane);
    }

    private HitmarkEvent decodeHitmark(long off, int len) {
        if (len < Layout.HITMARK_BODY_BYTES) {
            return null;
        }
        return new HitmarkEvent(
                ring.get(ValueLayout.JAVA_INT, off + Layout.HITMARK_TARGET_INDEX_OFFSET),
                ring.get(ValueLayout.JAVA_BYTE, off + Layout.HITMARK_TARGET_TYPE_OFFSET),
                ring.get(ValueLayout.JAVA_INT, off + Layout.HITMARK_TYPE_OFFSET),
                ring.get(ValueLayout.JAVA_INT, off + Layout.HITMARK_DAMAGE_OFFSET),
                ring.get(ValueLayout.JAVA_INT, off + Layout.HITMARK_CYCLE_OFFSET));
    }

    private HeadbarEvent decodeHeadbar(long off, int len) {
        if (len < Layout.HEADBAR_BODY_BYTES) {
            return null;
        }
        return new HeadbarEvent(
                ring.get(ValueLayout.JAVA_INT, off + Layout.HEADBAR_TARGET_INDEX_OFFSET),
                ring.get(ValueLayout.JAVA_BYTE, off + Layout.HEADBAR_TARGET_TYPE_OFFSET),
                ring.get(ValueLayout.JAVA_INT, off + Layout.HEADBAR_TYPE_OFFSET),
                ring.get(ValueLayout.JAVA_INT, off + Layout.HEADBAR_VALUE_OFFSET));
    }

    private GameEvent decodeWalk(long off, int len, int outcome) {
        if (len < 8) {
            return null;
        }
        int targetX = ring.get(ValueLayout.JAVA_INT, off);
        int targetY = ring.get(ValueLayout.JAVA_INT, off + 4);
        return switch (outcome) {
            case 0 -> new WalkArrivedEvent(targetX, targetY);
            case 1 -> new WalkCancelledEvent(targetX, targetY);
            case 2 -> new WalkFailedEvent(targetX, targetY);
            default -> null;
        };
    }

    private String readUtf8(long off, int len) {
        if (len <= 0) {
            return "";
        }
        byte[] tmp = new byte[len];
        MemorySegment.copy(ring, ValueLayout.JAVA_BYTE, off, tmp, 0, len);
        return new String(tmp, StandardCharsets.UTF_8);
    }
}
