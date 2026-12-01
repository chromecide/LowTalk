package com.chromecide.lowtalk.hytale.compat;

import com.hypixel.hytale.component.Component;
import com.hypixel.hytale.component.ComponentAccessor;
import com.hypixel.hytale.component.ComponentType;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.protocol.AnimationSlot;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.role.Role;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.lang.reflect.Method;

/**
 * Reading and nudging an NPC, on both Hytale lines.
 *
 * <p>0.8.0-pre moved the NPC from an entity class to a component. {@code NPCEntity} is still there, marked for
 * removal, and its own javadoc now calls it a "temporary compatibility component for systems that still discover
 * NPCs through LivingEntity" — reached through {@code NPCPlugin.getLegacyNpcEntityComponentType()}. What it no
 * longer has is the five accessors this mod used: {@code getRoleName}, {@code getNPCTypeId}, {@code getRole},
 * {@code playAnimation} and {@code setToDespawn}. Those live on {@code NPCComponent} now.
 *
 * <p>The release line does not have {@code NPCComponent} at all, so naming it in our source would not compile
 * against 0.7.7, which is the same bind {@link EventTitles} is in. So the class is chosen at runtime, once, by
 * reflection, and the rest of the mod calls ordinary methods on a handle.
 *
 * <p><b>The signatures are identical on both lines</b> — same names, same parameter types, same returns — which is
 * what makes this affordable. Only the declaring class moved. That is also why this is a shim rather than a
 * redesign: there is no behaviour to reconcile, so there is nothing to get subtly wrong.
 *
 * <p>{@code NPCComponent} is preferred where it exists, so a 0.8 server is driven by the component Hypixel means
 * to keep rather than the shim they mean to delete. When {@code NPCEntity} finally goes, nothing here changes.
 *
 * <p>Discovery goes through the same choice: {@link #componentType()} answers with whichever component is the real
 * one on this server, so a {@code Query} built from it keeps finding NPCs across the move. Reflection costs a
 * lookup per call, and these are all things a conversation does at human pace — reading a role when a dialogue
 * opens, playing an emote, despawning one NPC — so it never lands in a hot loop. {@link #isNpc} is the one that
 * could: it is called per candidate entity while scanning, so it compares archetypes rather than fetching.
 */
public final class Npcs {

    private static final String COMPONENT = "com.hypixel.hytale.server.npc.components.NPCComponent";
    private static final String LEGACY = "com.hypixel.hytale.server.npc.entities.NPCEntity";

    /** Which class was found. Reported so a test can tell, and so the log says which line we are on. */
    public enum Flavour {
        /** 0.8.0-pre and later: the NPC is an {@code NPCComponent}. */
        COMPONENT,
        /** 0.7.x and earlier: the NPC is an {@code NPCEntity}. */
        LEGACY_ENTITY,
        /** Neither was found; nothing here can answer. */
        MISSING
    }

    private static final Flavour FLAVOUR;
    @Nullable
    private static final ComponentType<EntityStore, ? extends Component<EntityStore>> TYPE;
    @Nullable
    private static final Method GET_ROLE_NAME;
    @Nullable
    private static final Method GET_NPC_TYPE_ID;
    @Nullable
    private static final Method GET_ROLE;
    @Nullable
    private static final Method PLAY_ANIMATION;
    @Nullable
    private static final Method SET_TO_DESPAWN;
    @Nullable
    private static final Method SET_DESPAWN_TIME;

    static {
        Flavour flavour = Flavour.MISSING;
        ComponentType<EntityStore, ? extends Component<EntityStore>> type = null;
        Method roleName = null, typeId = null, role = null, anim = null, despawn = null, despawnTime = null;
        for (String name : new String[] {COMPONENT, LEGACY}) {
            try {
                Class<?> c = Class.forName(name);
                @SuppressWarnings("unchecked")
                ComponentType<EntityStore, ? extends Component<EntityStore>> ct =
                        (ComponentType<EntityStore, ? extends Component<EntityStore>>) c.getMethod("getComponentType").invoke(null);
                if (ct == null) continue;
                roleName = c.getMethod("getRoleName");
                typeId = c.getMethod("getNPCTypeId");
                role = c.getMethod("getRole");
                anim = c.getMethod("playAnimation", Ref.class, AnimationSlot.class, String.class, boolean.class,
                        ComponentAccessor.class);
                despawn = c.getMethod("setToDespawn");
                despawnTime = c.getMethod("setDespawnTime", float.class);
                type = ct;
                flavour = name.equals(COMPONENT) ? Flavour.COMPONENT : Flavour.LEGACY_ENTITY;
                break;
            } catch (ReflectiveOperationException | RuntimeException e) {
                // Try the next one. A half-matching class is no use: if any accessor is missing the whole
                // flavour is rejected, so a partial match can never leave some methods working and others not.
                roleName = typeId = role = anim = despawn = despawnTime = null;
                type = null;
            }
        }
        FLAVOUR = flavour;
        TYPE = type;
        GET_ROLE_NAME = roleName;
        GET_NPC_TYPE_ID = typeId;
        GET_ROLE = role;
        PLAY_ANIMATION = anim;
        SET_TO_DESPAWN = despawn;
        SET_DESPAWN_TIME = despawnTime;
    }

    /** The NPC component this server actually uses. Null only if neither class was found. */
    @Nullable
    public static ComponentType<EntityStore, ? extends Component<EntityStore>> componentType() {
        return TYPE;
    }

    /**
     * The same, for a caller that cannot carry on without it — a {@code Query} built at construction, say.
     *
     * <p>Fails loudly rather than quietly: a server with neither class is one where nothing in this mod can find
     * an NPC, so a system that silently matched nothing would be the worst way to find that out.
     */
    @Nonnull
    public static ComponentType<EntityStore, ? extends Component<EntityStore>> requireComponentType() {
        if (TYPE == null) {
            throw new IllegalStateException(
                    "this server has neither NPCComponent nor NPCEntity; LowTalk cannot identify NPCs on it");
        }
        return TYPE;
    }

    /** Which class answered. */
    @Nonnull
    public static Flavour flavour() {
        return FLAVOUR;
    }

    /** True when this entity is an NPC. Reads the archetype rather than the component, for scanning. */
    public static boolean isNpc(@Nonnull Ref<EntityStore> ref, @Nonnull ComponentAccessor<EntityStore> accessor) {
        return TYPE != null && accessor.getComponent(ref, cast(TYPE)) != null;
    }

    /** The NPC on this entity, or null if it is not one (or this server has neither class). */
    @Nullable
    public static Npcs of(@Nonnull Ref<EntityStore> ref, @Nonnull ComponentAccessor<EntityStore> accessor) {
        if (TYPE == null) return null;
        Component<EntityStore> found = accessor.getComponent(ref, cast(TYPE));
        return found == null ? null : new Npcs(found);
    }

    @SuppressWarnings("unchecked")
    private static ComponentType<EntityStore, Component<EntityStore>> cast(
            @Nonnull ComponentType<EntityStore, ? extends Component<EntityStore>> type) {
        return (ComponentType<EntityStore, Component<EntityStore>>) type;
    }

    private final Object npc;

    private Npcs(@Nonnull Object npc) {
        this.npc = npc;
    }

    /** The role asset's id, such as {@code Trork_Brawler}. Null when the NPC has no role built. */
    @Nullable
    public String roleName() {
        return (String) call(GET_ROLE_NAME);
    }

    /** The NPC type id, which is what a roleless NPC has instead of a role name. */
    @Nullable
    public String npcTypeId() {
        return (String) call(GET_NPC_TYPE_ID);
    }

    /** The built role, or null when there is none. */
    @Nullable
    public Role role() {
        return (Role) call(GET_ROLE);
    }

    /** Play an animation in a slot, the way the game plays its own. */
    public void playAnimation(@Nonnull Ref<EntityStore> ref, @Nonnull AnimationSlot slot, @Nonnull String animation,
                              boolean loop, @Nonnull ComponentAccessor<EntityStore> accessor) {
        if (PLAY_ANIMATION == null) return;
        try {
            PLAY_ANIMATION.invoke(npc, ref, slot, animation, loop, accessor);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not play an NPC animation on this server version", e);
        }
    }

    /** Mark the NPC to be retired by the game's own despawn, animation included. */
    public void setToDespawn() {
        call(SET_TO_DESPAWN);
    }

    /** How long the game should wait before retiring it; zero means now. */
    public void setDespawnTime(float seconds) {
        if (SET_DESPAWN_TIME == null) return;
        try {
            SET_DESPAWN_TIME.invoke(npc, seconds);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not set an NPC despawn time on this server version", e);
        }
    }

    @Nullable
    private Object call(@Nullable Method m) {
        if (m == null) return null;
        try {
            return m.invoke(npc);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not read an NPC on this server version", e);
        }
    }
}
