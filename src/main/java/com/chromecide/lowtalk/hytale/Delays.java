package com.chromecide.lowtalk.hytale;

import com.chromecide.lowtalk.LowTalkPlugin;
import com.hypixel.hytale.server.core.util.thread.TickingThread;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.system.tick.TickingSystem;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import javax.annotation.Nonnull;
import java.util.Iterator;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Level;

/**
 * Everything in this mod that has to happen later, driven by the world's own tick.
 *
 * <p>0.8.0-pre removed {@code World.scheduleAfter}. It is not deprecated, it is gone, and the name does not occur
 * anywhere in the 0.8 server source: {@code World} still implements {@code Executor} for work that should run on
 * its thread now, but there is no delayed-task API left at all. So the four things in LowTalk that waited — three
 * of them a {@code <<wait>>} in a conversation, one the test corridor unloading after a teleport — needed another
 * clock.
 *
 * <p><b>The clock is the tick counter, not an accumulated delta.</b> A due time is recorded as a tick number and
 * compared against {@code World.getTick()}, which makes this correct however often the server calls {@code tick}:
 * reading a counter twice in the same tick cannot advance anything twice, where subtracting {@code dt} twice
 * would. Both are present and identical on the release and pre-release lines, so one source tree still builds
 * for both and nothing here is version-specific.
 *
 * <p><b>Thread affinity is the thing to be careful about.</b> One system instance is shared by every world —
 * {@code EntityStore.REGISTRY} is static and attaching a store does not clone systems — and each world is a
 * ticking thread of its own, so this method runs on several threads at once. That is the bug LowTalk already had
 * once, in {@code NpcHintSystem}, when three plain HashMaps were written by every world every tick. So: the world
 * is taken from the store being ticked, sessions are filtered to that world before any of them is advanced, and a
 * queued action names the world it belongs to and is only ever run by that world's thread. The queue is concurrent
 * because the thread that arms an action is not always the thread that will run it.
 *
 * <p>Being static rather than instance state is deliberate and makes no difference to safety: with one shared
 * instance, an instance field would be exactly as cross-thread as a static one. It is static so that a caller can
 * arm something without being handed the system, and so nobody reads per-instance isolation into it that is not
 * there.
 */
public final class Delays extends TickingSystem<EntityStore> {

    /** An action waiting for its world to reach a tick. */
    private record Entry(@Nonnull World world, long dueTick, @Nonnull Runnable action, @Nonnull String what) {}

    private static final Queue<Entry> PENDING = new ConcurrentLinkedQueue<>();

    private final LowTalkPlugin plugin;

    public Delays(@Nonnull LowTalkPlugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Run something on a world's thread once that world has ticked on by {@code seconds}.
     *
     * <p>At least one tick always passes, so {@code after(world, 0, ...)} still means "not in this tick" rather
     * than "now" — a caller who wants now has {@code World.execute}. {@code what} is only for the log when the
     * action throws, so a failure names itself instead of arriving as a bare stack trace.
     */
    public static void after(@Nonnull World world, double seconds, @Nonnull String what, @Nonnull Runnable action) {
        PENDING.add(new Entry(world, world.getTick() + ticksFor(seconds), action, what));
    }

    /**
     * How many ticks a delay of this many seconds is, at the server's tick rate.
     *
     * <p>Never fewer than one, so "later" always means a later tick: a zero or negative delay that resolved to
     * the current tick would run inside the tick that armed it, which for a conversation means recursing through
     * {@code advance} rather than yielding. Not capped — a ceiling is the caller's rule, not arithmetic's, and
     * {@code <<wait>>} applies its own.
     *
     * <p>Reads {@code TickingThread.TPS} rather than hardcoding 30, so a server that changes its rate changes
     * this with it. Package-private because its only callers are here and the dialogue session, and its only
     * other reader is the test that pins these edges.
     */
    static long ticksFor(double seconds) {
        return Math.max(1L, Math.round(seconds * TickingThread.TPS));
    }

    /** Forget everything queued. For shutdown and for tests, so one case cannot leak into the next. */
    public static void clear() {
        PENDING.clear();
    }

    /** How many actions are waiting. For tests and for {@code /lowtalk info}. */
    public static int pending() {
        return PENDING.size();
    }

    @Override
    public void tick(float dt, int index, @Nonnull Store<EntityStore> store) {
        World world = store.getExternalData().getWorld();
        if (world == null) return;

        plugin.getSessions().tickWaits(world);

        for (Iterator<Entry> it = PENDING.iterator(); it.hasNext(); ) {
            Entry e = it.next();
            if (e.world() != world || world.getTick() < e.dueTick()) continue;
            // Claim it before running it: removing first means a second call in the same tick, from this thread
            // or another, finds nothing left to run.
            it.remove();
            try {
                e.action().run();
            } catch (RuntimeException ex) {
                plugin.getLogger().at(Level.WARNING).log("delayed action '%s' failed: %s", e.what(), ex.toString());
            }
        }
    }
}
