package com.chromecide.lowtalk.hytale;

import com.chromecide.lowtalk.LowTalkPlugin;

import com.chromecide.lowtalk.model.Dialogue;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** One session per player at a time. */
public class SessionManager {

    private final LowTalkPlugin plugin;
    private final Map<UUID, DialogueSession> sessions = new ConcurrentHashMap<>();

    public SessionManager(@Nonnull LowTalkPlugin plugin) {
        this.plugin = plugin;
    }

    @Nullable
    public DialogueSession get(UUID playerId) {
        return sessions.get(playerId);
    }

    /** World thread only. Ends any session the player already has. */
    @Nullable
    public DialogueSession open(@Nonnull Dialogue dialogue, @Nonnull PlayerRef player, @Nonnull Ref<EntityStore> playerEntity,
                                @Nonnull Store<EntityStore> store, @Nonnull World world, @Nonnull NpcInfo npc,
                                @Nonnull com.chromecide.lowtalk.api.Opener opener) {
        DialogueSession existing = sessions.remove(player.getUuid());
        if (existing != null) existing.end();
        DialogueSession s = DialogueSession.open(plugin, plugin.getFunctions(), dialogue, player, playerEntity, store, world, npc, opener);
        if (s != null) sessions.put(player.getUuid(), s);
        return s;
    }

    /** Open starting in a named node (the editor's Test button). World thread only. */
    @Nullable
    public DialogueSession openAt(@Nonnull Dialogue dialogue, @Nonnull String startNode, @Nonnull PlayerRef player, @Nonnull Ref<EntityStore> playerEntity,
                                  @Nonnull Store<EntityStore> store, @Nonnull World world, @Nonnull NpcInfo npc,
                                @Nonnull com.chromecide.lowtalk.api.Opener opener) {
        DialogueSession existing = sessions.remove(player.getUuid());
        if (existing != null) existing.end();
        DialogueSession s = DialogueSession.open(plugin, plugin.getFunctions(), dialogue, player, playerEntity, store, world, npc, opener, startNode);
        if (s != null) sessions.put(player.getUuid(), s);
        return s;
    }

    /** Open with an optional NPC; null means a narrator conversation. World thread only. */
    @Nullable
    public DialogueSession openFor(@Nonnull Dialogue dialogue, @Nonnull PlayerRef player, @Nonnull Ref<EntityStore> playerEntity,
                                   @Nonnull Store<EntityStore> store, @Nonnull World world, @Nullable NpcInfo npc,
                                   @Nonnull com.chromecide.lowtalk.api.Opener opener) {
        return open(dialogue, player, playerEntity, store, world, npc == null ? NpcInfo.narrator(dialogue) : npc, opener);
    }

    /**
     * Build a session whose page the caller will open (the game's OpenCustomUI interaction does this). The session is
     * registered and started as if open; the page is returned through {@link DialogueSession#getPage()}.
     */
    @Nullable
    public DialogueSession prepareFor(@Nonnull Dialogue dialogue, @Nonnull PlayerRef player, @Nonnull Ref<EntityStore> playerEntity,
                                      @Nonnull Store<EntityStore> store, @Nonnull World world, @Nullable NpcInfo npc,
                                      @Nonnull com.chromecide.lowtalk.api.Opener opener) {
        if (npc == null) npc = NpcInfo.narrator(dialogue);
        DialogueSession existing = sessions.remove(player.getUuid());
        if (existing != null) existing.end();
        DialogueSession s = DialogueSession.prepare(plugin, plugin.getFunctions(), dialogue, player, playerEntity, store, world, npc, opener);
        if (s != null) {
            sessions.put(player.getUuid(), s);
            s.afterOpen();
        }
        return s;
    }

    public void removeEnded(DialogueSession s) {
        sessions.remove(s.getPlayer().getUuid(), s);
    }

    public void end(UUID playerId) {
        DialogueSession s = sessions.remove(playerId);
        if (s != null) s.end();
    }

    /** End every session (reload, shutdown). Safe from any thread; each session closes on its own world thread. */
    /**
     * Carry on any conversation in this world whose {@code <<wait>>} is up.
     *
     * <p>Filtered by world on purpose. One {@link Delays} instance is shared by every world and each world ticks
     * on its own thread, so ticking every session from whichever thread arrived first would advance a conversation
     * off its own world's thread. The map is concurrent and its values are weakly consistent, so a session ending
     * itself while this runs is safe.
     */
    public void tickWaits(@Nonnull World world) {
        for (DialogueSession s : sessions.values()) {
            if (s.getWorld() != world) continue;
            s.tickWait();
        }
    }

    public void endAll() {
        List<DialogueSession> all = new ArrayList<>(sessions.values());
        sessions.clear();
        for (DialogueSession s : all) {
            s.getWorld().execute(s::end);
        }
    }

    public boolean isTalkingTo(UUID npcId) {
        for (DialogueSession s : sessions.values()) {
            if (!s.isEnded() && s.getNpcId().equals(npcId)) return true;
        }
        return false;
    }

    /** End every conversation with this NPC (it was removed or despawned). World thread of the NPC. */
    public int endTalkingTo(UUID npcId) {
        int n = 0;
        for (DialogueSession s : new ArrayList<>(sessions.values())) {
            if (!s.isEnded() && s.getNpcId().equals(npcId)) {
                sessions.remove(s.getPlayer().getUuid(), s);
                s.end();
                n++;
            }
        }
        return n;
    }

    public int count() {
        return sessions.size();
    }
}
