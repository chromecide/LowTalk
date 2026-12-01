package com.chromecide.lowtalk.hytale;

import com.hypixel.hytale.server.core.util.thread.TickingThread;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The arithmetic behind every pause in the mod.
 *
 * <p>0.8.0-pre removed {@code World.scheduleAfter}, so a delay is now a tick number compared against the world's
 * own counter instead of a duration handed to the server. That swap moved {@code <<wait>>} from milliseconds to
 * ticks, and an off-by-one in that conversion is the kind of thing nothing would notice: a dialogue would still
 * work, just a thirtieth of a second out, or — in the one case that actually matters — not yield at all.
 *
 * <p>So these pin the three edges rather than the happy path: that a delay is never zero ticks, that the cap is
 * the dialogue's rule and not the arithmetic's, and that the rate comes from the server rather than a literal.
 */
class WaitTicksTest {

    @Test
    @DisplayName("a delay is never zero ticks, so later always means a later tick")
    void aDelayAlwaysCostsAtLeastOneTick() {
        assertEquals(1L, Delays.ticksFor(0.0), "zero seconds");
        assertEquals(1L, Delays.ticksFor(-5.0), "a negative delay, which a dialogue could ask for");
        assertEquals(1L, Delays.ticksFor(0.001), "a delay too small to round up to a tick");
    }

    @Test
    @DisplayName("seconds convert at the server's own tick rate, not a hardcoded one")
    void secondsConvertAtTheServersRate() {
        assertEquals(TickingThread.TPS, Delays.ticksFor(1.0), "one second");
        assertEquals(TickingThread.TPS * 2L, Delays.ticksFor(2.0), "two seconds");
        assertEquals(Math.round(0.5 * TickingThread.TPS), Delays.ticksFor(0.5), "half a second");
    }

    @Test
    @DisplayName("ticksFor does not cap, because a ceiling belongs to the caller")
    void theArithmeticItselfDoesNotCap() {
        assertEquals(TickingThread.TPS * 600L, Delays.ticksFor(600.0),
                "ten minutes, for a caller that has no reason to cap -- the corridor unload does not");
    }

    @Test
    @DisplayName("a <<wait>> is capped at thirty seconds however long it asks for")
    void aDialogueWaitIsCapped() {
        long cap = Delays.ticksFor(DialogueSession.MAX_WAIT_SECONDS);
        assertEquals(cap, DialogueSession.waitTicks(DialogueSession.MAX_WAIT_SECONDS), "exactly the cap");
        assertEquals(cap, DialogueSession.waitTicks(120.0), "two minutes, which a creator can write");
        assertEquals(cap, DialogueSession.waitTicks(Double.MAX_VALUE), "and anything at all");
        assertTrue(DialogueSession.waitTicks(1.0) < cap, "a short wait is still short");
    }

    @Test
    @DisplayName("a capped wait still yields, so the cap cannot be mistaken for a floor")
    void aCappedWaitStillYields() {
        assertTrue(DialogueSession.waitTicks(0.0) >= 1L, "zero");
        assertTrue(DialogueSession.waitTicks(-1.0) >= 1L, "negative");
    }
}
