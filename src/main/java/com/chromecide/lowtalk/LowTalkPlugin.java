package com.chromecide.lowtalk;

import com.chromecide.lowtalk.api.DialogueListener;
import com.chromecide.lowtalk.hytale.DialogueRegistry;
import com.chromecide.lowtalk.hytale.DialogueSession;
import com.chromecide.lowtalk.hytale.EffectRegistry;
import com.chromecide.lowtalk.hytale.FunctionRegistry;
import com.chromecide.lowtalk.hytale.LowTalkCommand;
import com.chromecide.lowtalk.hytale.LowTalkConfig;
import com.chromecide.lowtalk.hytale.NpcGoneSystem;
import com.chromecide.lowtalk.hytale.NpcHintSystem;
import com.chromecide.lowtalk.hytale.NpcUseSystem;
import com.chromecide.lowtalk.hytale.SessionManager;
import com.chromecide.lowtalk.hytale.VariableStore;
import com.chromecide.lowtalk.hytale.effects.BuiltinEffects;
import com.chromecide.lowtalk.hytale.functions.BuiltinFunctions;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.event.events.player.PlayerDisconnectEvent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.JavaPluginInit;
import com.hypixel.hytale.server.core.util.Config;

import javax.annotation.Nonnull;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;

/**
 * LowTalk: hand-written branching dialogue for NPCs.
 *
 * The parser and runtime live in their own packages with no dependency on the server;
 * everything that touches Hytale is under {@code hytale}.
 */
public class LowTalkPlugin extends JavaPlugin implements DialogueSession.Host {
    private com.chromecide.lowtalk.hytale.BlockBindings blockBindings;
    private com.chromecide.lowtalk.hytale.PropBindings propBindings;
    private final com.chromecide.lowtalk.hytale.presentation.PresentationResolver presentation =
            new com.chromecide.lowtalk.hytale.presentation.PresentationResolver(
                    d -> this.registry == null ? "" : this.registry.packOf(d),
                    id -> { if (this.registry == null) return ""; DialogueRegistry.Loaded l = this.registry.loadedFor(id); return l == null ? "" : l.pack(); });

    private static LowTalkPlugin instance;

    private final Config<LowTalkConfig> config;
    private VariableStore store;
    private com.hypixel.hytale.component.ResourceType<
            com.hypixel.hytale.server.core.universe.world.storage.EntityStore,
            com.chromecide.lowtalk.hytale.NpcHintState> hintStateType;
    private DialogueRegistry registry;
    private FunctionRegistry functions;
    private EffectRegistry effects;
    private SessionManager sessions;
    private final List<DialogueListener> listeners = new CopyOnWriteArrayList<>();

    public LowTalkPlugin(@Nonnull JavaPluginInit init) {
        super(init);
        instance = this;
        this.config = this.withConfig("lowtalk", LowTalkConfig.CODEC);
    }

    @Override
    protected void setup() {
        config.save();
        com.chromecide.lowtalk.hytale.compat.AssetLoadOrderFix.apply(getLogger());
        LowTalkConfig cfg = config.get();
        Path data = getDataDirectory();

        this.store = new VariableStore(data.resolve("data"), getLogger());
        this.functions = new FunctionRegistry();
        this.effects = new EffectRegistry();
        BuiltinFunctions.register(functions);
        BuiltinEffects.register(effects, this);
        com.chromecide.lowtalk.hytale.effects.WorldEffects.register(effects, this);
        com.chromecide.lowtalk.hytale.effects.WorldEffects.registerMedia(effects, this);
        com.chromecide.lowtalk.hytale.effects.NpcEffects.register(effects, this);
        this.sessions = new SessionManager(this);
        this.registry = new DialogueRegistry(data.resolve(cfg.getDialoguesFolder()), getLogger(), effects.names(), functions.names());

        if (cfg.isCopyExamples()) {
            registry.copyExamplesIfEmpty();
        }
        // Dialogues load in start(): by then every plugin that depends on LowTalk has registered its commands and
        // functions (so they validate as known), and the game's assets are loaded (so id checks can run).

        this.getEntityStoreRegistry().registerSystem(new NpcUseSystem(this));
        this.blockBindings = new com.chromecide.lowtalk.hytale.BlockBindings(data.resolve("data"), getLogger());
        this.propBindings = new com.chromecide.lowtalk.hytale.PropBindings(data.resolve("data"), getLogger());
        this.getEntityStoreRegistry().registerSystem(new com.chromecide.lowtalk.hytale.BlockUseSystem(this));
        this.getEntityStoreRegistry().registerSystem(new NpcGoneSystem(this));
        this.getEntityStoreRegistry().registerSystem(new com.chromecide.lowtalk.hytale.PropSupport.EnsureInteractions(this));
        // Registered before the system that reads it. Per store, so each world keeps its own copy.
        this.hintStateType = this.getEntityStoreRegistry()
                .registerResource(com.chromecide.lowtalk.hytale.NpcHintState.class,
                        com.chromecide.lowtalk.hytale.NpcHintState::new);
        this.getEntityStoreRegistry().registerSystem(new NpcHintSystem(this));
        // Drives every pause in the mod from the world's own tick, since 0.8.0-pre removed World.scheduleAfter.
        this.getEntityStoreRegistry().registerSystem(new com.chromecide.lowtalk.hytale.Delays(this));
        this.getEventRegistry().registerGlobal(PlayerDisconnectEvent.class, e -> {
            java.util.UUID leaving = e.getPlayerRef().getUuid();
            sessions.end(leaving);
            // Flush and drop this player's cached records. Without it the cache grows one entry per
            // player, plus one per player-and-NPC pair they ever spoke to, and never shrinks.
            if (store != null) store.evictPlayer(leaving);
        });
        this.getCommandRegistry().registerCommand(new LowTalkCommand(this));
        this.getEventRegistry().registerGlobal(com.hypixel.hytale.server.core.event.events.player.PlayerReadyEvent.class,
                e -> com.chromecide.lowtalk.hytale.integrations.JoinTriggers.onPlayerReady(this, e));
        registerGameHooks();

    }

    /**
     * Say which dialogues can act with the console's authority, and which ask players to type.
     *
     * <p>{@code <<run>>} executes a server command as the console, so a dialogue that uses it is as powerful as
     * an operator. Dialogues arrive in asset packs, and a pack can come from anybody, so an owner is told at
     * startup exactly which files have that power rather than having to go looking. Both features can be
     * switched off in the config.
     */
    private void reportPowerfulDialogues() {
        List<String> runs = new java.util.ArrayList<>();
        List<String> asks = new java.util.ArrayList<>();
        for (com.chromecide.lowtalk.model.Dialogue d : registry.all()) {
            try {
                java.util.Set<String> used = com.chromecide.lowtalk.parser.Outline.of(d).commandsUsed();
                if (used.contains("run")) runs.add(d.id());
                if (used.contains("input")) asks.add(d.id());
            } catch (RuntimeException e) {
                getLogger().at(Level.WARNING).log("Could not outline %s: %s", d.id(), e.toString());
            }
        }
        LowTalkConfig cfg = config.get();
        if (!runs.isEmpty()) {
            getLogger().at(Level.WARNING).log(
                    "%d dialogue(s) use <<run>>, which executes server commands as the console: %s. %s",
                    runs.size(), String.join(", ", runs),
                    cfg.isAllowRun()
                            ? "AllowRunCommand is on, so they may do anything an operator can."
                            : "AllowRunCommand is off by default, so those commands are refused; set it to true in "
                              + getDataDirectory().resolve("lowtalk.json") + " if you trust them.");
        }
        if (!asks.isEmpty() && !cfg.isAllowInput()) {
            getLogger().at(Level.INFO).log("%d dialogue(s) ask players to type something, which AllowPlayerInput turns off: %s",
                    asks.size(), String.join(", ", asks));
        }
    }

    /**
     * Plug LowTalk into the game's own extension points: a trigger-volume effect (shows up in the in-game Trigger
     * Volume Tool), a page for the stock OpenCustomUI interaction, and a choice interaction for shop-style pages.
     */
    private void registerGameHooks() {
        try {
            com.hypixel.hytale.server.npc.NPCPlugin.get()
                    .registerCoreComponentType(com.chromecide.lowtalk.hytale.npc.BuilderActionLowTalkOpenDialogue.TYPE_ID,
                            com.chromecide.lowtalk.hytale.npc.BuilderActionLowTalkOpenDialogue::new)
                    .registerCoreComponentType(com.chromecide.lowtalk.hytale.npc.BuilderSensorLowTalkCondition.TYPE_ID,
                            com.chromecide.lowtalk.hytale.npc.BuilderSensorLowTalkCondition::new);
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register the LowTalk NPC role components");
        }
        try {
            com.chromecide.lowtalk.hytale.objectives.ObjectiveNodes.register(this);
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register the LowTalkNode objective task");
        }
        try {
            com.chromecide.lowtalk.hytale.json.JsonDialogues.register(this);
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register the JSON dialogue asset type");
        }
        // The title styles a creator may pick are the game's own, read off its style enum, so a version that adds
        // one needs no change here. Said out loud because which call the server has decides what <<title>> can do.
        try {
            com.chromecide.lowtalk.editor.CommandSpecs.setTitleStyles(
                    com.chromecide.lowtalk.hytale.compat.EventTitles.styleNames());
            getLogger().at(Level.INFO).log("Title styles: %s (%s)",
                    String.join(", ", com.chromecide.lowtalk.hytale.compat.EventTitles.styleNames()),
                    com.chromecide.lowtalk.hytale.compat.EventTitles.flavour());
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not read the game's title styles");
        }

        // Which class this server keeps its NPCs in. Said out loud for the same reason the title styles are:
        // it is chosen by reflection, so without a line in the log the only way to know which branch a server
        // took is to watch an NPC behave. LEGACY_ENTITY on 0.7.x, COMPONENT from 0.8.0-pre, and MISSING would
        // mean nothing in this mod can find an NPC at all -- worth seeing at boot rather than at first use.
        com.chromecide.lowtalk.hytale.compat.Npcs.Flavour npcs =
                com.chromecide.lowtalk.hytale.compat.Npcs.flavour();
        if (npcs == com.chromecide.lowtalk.hytale.compat.Npcs.Flavour.MISSING) {
            getLogger().at(Level.SEVERE).log("No NPC component found on this server; NPC dialogues cannot work");
        } else {
            getLogger().at(Level.INFO).log("NPCs read as: %s", npcs);
        }
        try {
            com.hypixel.hytale.builtin.triggervolumes.TriggerVolumesPlugin tv = com.hypixel.hytale.builtin.triggervolumes.TriggerVolumesPlugin.get();
            tv.registerEffectType(
                    com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerEffect.TYPE_ID,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerEffect.class,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerEffect.CODEC);
            // The Trigger Volume Tool shows a picker of loaded dialogue ids for the effect's Dialogue field.
            tv.registerAssetSource(com.chromecide.lowtalk.hytale.json.JsonDialogues.DATASET_DIALOGUES, () -> registry.ids());
            tv.registerAssetField(com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerEffect.TYPE_ID, "Dialogue",
                    com.chromecide.lowtalk.hytale.json.JsonDialogues.DATASET_DIALOGUES);
            tv.registerConditionType(com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerCondition.TYPE_ID,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerCondition.class,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerCondition.CODEC);
            tv.registerAssetField(com.chromecide.lowtalk.hytale.integrations.LowTalkTriggerCondition.TYPE_ID, "Dialogue",
                    com.chromecide.lowtalk.hytale.json.JsonDialogues.DATASET_DIALOGUES);
            tv.registerEffectType(com.chromecide.lowtalk.hytale.integrations.LowTalkSetVariableEffect.TYPE_ID,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkSetVariableEffect.class,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkSetVariableEffect.CODEC);
            tv.registerAssetField(com.chromecide.lowtalk.hytale.integrations.LowTalkSetVariableEffect.TYPE_ID, "Dialogue",
                    com.chromecide.lowtalk.hytale.json.JsonDialogues.DATASET_DIALOGUES);
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register the LowTalkDialogue trigger effect");
        }
        try {
            this.getCodecRegistry(com.hypixel.hytale.server.core.modules.interaction.interaction.config.server.OpenCustomUIInteraction.PAGE_CODEC)
                    .register(com.chromecide.lowtalk.hytale.integrations.LowTalkPageSupplier.TYPE_ID,
                            com.chromecide.lowtalk.hytale.integrations.LowTalkPageSupplier.class,
                            com.chromecide.lowtalk.hytale.integrations.LowTalkPageSupplier.CODEC);
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register the LowTalk page for OpenCustomUI interactions");
        }
        try {
            com.hypixel.hytale.builtin.asseteditor.AssetEditorPlugin.get().getAssetTypeRegistry()
                    .registerAssetType(new com.chromecide.lowtalk.hytale.integrations.LowTalkAssetTypeHandler(this));
            this.getEventRegistry().register(com.hypixel.hytale.builtin.asseteditor.event.AssetEditorSelectAssetEvent.class,
                    e -> com.chromecide.lowtalk.hytale.integrations.LowTalkAssetTypeHandler.onSelect(this, e));
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register .talk files with the Asset Editor");
        }
        try {
            com.chromecide.lowtalk.hytale.ToolTargetInteraction.install(this);
            com.hypixel.hytale.server.core.modules.interaction.interaction.config.Interaction.CODEC.register(
                    com.chromecide.lowtalk.hytale.ToolTargetInteraction.TYPE_ID,
                    com.chromecide.lowtalk.hytale.ToolTargetInteraction.class,
                    com.chromecide.lowtalk.hytale.ToolTargetInteraction.CODEC);
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register the LowTalkTarget interaction");
        }
        try {
            com.hypixel.hytale.server.core.entity.entities.player.pages.choices.ChoiceInteraction.CODEC.register(
                    com.chromecide.lowtalk.hytale.integrations.LowTalkChoiceInteraction.TYPE_ID,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkChoiceInteraction.class,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkChoiceInteraction.CODEC);
            com.hypixel.hytale.server.core.entity.entities.player.pages.choices.ChoiceRequirement.CODEC.register(
                    com.chromecide.lowtalk.hytale.integrations.LowTalkChoiceRequirement.TYPE_ID,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkChoiceRequirement.class,
                    com.chromecide.lowtalk.hytale.integrations.LowTalkChoiceRequirement.CODEC);
        } catch (RuntimeException e) {
            getLogger().at(Level.WARNING).withCause(e).log("Could not register the LowTalkDialogue choice interaction");
        }
    }

    @Override
    protected void start() {
        reloadPresentation();
        DialogueRegistry.LoadReport report = registry.reload(false);
        logReport(report);
        getLogger().at(Level.INFO).log("LowTalk ready: %d dialogue(s) from %s", report.loaded(), registry.getFolder());
        // The corridor is only refreshed by `testworld build`, so a new jar leaves the old stations in place and
        // whoever walks them is testing the previous build without being told.
        java.util.List<String> stale = registry.staleTestDialogues();
        if (!stale.isEmpty()) {
            getLogger().at(Level.WARNING).log(
                    "%d test corridor dialogue(s) on disk differ from this build (%s). Run /lowtalk testworld build "
                            + "to refresh them, or you are testing the previous version of those stations.",
                    stale.size(), String.join(", ", stale));
        }
        reportPowerfulDialogues();
        List<String> warnings = registry.checkAssets();
        for (String w : warnings) getLogger().at(Level.WARNING).log("%s", w);
        if (!warnings.isEmpty()) {
            getLogger().at(Level.WARNING).log("%d dialogue(s) reference ids that do not exist in the loaded assets", warnings.size());
        }
    }

    @Override
    protected void shutdown() {
        if (sessions != null) sessions.endAll();
        if (store != null) store.flush();
        if (blockBindings != null) blockBindings.flush();
        if (propBindings != null) propBindings.flush();
    }

    /** Reload dialogues; running sessions are ended so nobody is left inside a stale tree. */
    public DialogueRegistry.LoadReport reloadDialogues() {
        sessions.endAll();
        reloadPresentation();
        DialogueRegistry.LoadReport report = registry.reload();
        logReport(report);
        return report;
    }

    private void logReport(DialogueRegistry.LoadReport report) {
        for (String m : report.messages()) {
            getLogger().at(m.startsWith("error") ? Level.WARNING : Level.INFO).log("%s", m);
        }
        if (report.errors() > 0) {
            getLogger().at(Level.WARNING).log("%d dialogue error(s); files with errors were skipped", report.errors());
        }
    }

    // ---- DialogueSession.Host

    @Override
    public LowTalkConfig config() { return config.get(); }

    @Override
    public com.chromecide.lowtalk.hytale.presentation.Presentation presentation(com.chromecide.lowtalk.model.Dialogue dialogue) {
        return presentation.resolve(dialogue);
    }

    public com.chromecide.lowtalk.hytale.presentation.PresentationResolver getPresentation() { return presentation; }

    /** Read the server config's layout keys into the resolver and rescan every pack's Settings.json. */
    public void reloadPresentation() {
        LowTalkConfig cfg = config.get();
        com.chromecide.lowtalk.hytale.presentation.DialogueLayout def = com.chromecide.lowtalk.hytale.presentation.DialogueLayout.parse(cfg.getLayout());
        if (def == null && cfg.getLayout() != null && !cfg.getLayout().isBlank()) {
            getLogger().at(Level.WARNING).log("lowtalk.json: unknown Layout '%s' (use %s); using %s", cfg.getLayout(),
                    com.chromecide.lowtalk.hytale.presentation.DialogueLayout.keys(), com.chromecide.lowtalk.hytale.presentation.DialogueLayout.DEFAULT.key());
        }
        com.chromecide.lowtalk.hytale.presentation.DialogueLayout force = com.chromecide.lowtalk.hytale.presentation.DialogueLayout.parse(cfg.getForceLayout());
        if (force == null && cfg.getForceLayout() != null && !cfg.getForceLayout().isBlank()) {
            getLogger().at(Level.WARNING).log("lowtalk.json: unknown ForceLayout '%s' (use %s); not forcing", cfg.getForceLayout(),
                    com.chromecide.lowtalk.hytale.presentation.DialogueLayout.keys());
        }
        com.chromecide.lowtalk.hytale.presentation.History history = com.chromecide.lowtalk.hytale.presentation.History.parse(cfg.getHistory());
        if (history == null && cfg.getHistory() != null && !cfg.getHistory().isBlank()) {
            getLogger().at(Level.WARNING).log("lowtalk.json: unknown History '%s' (use %s); using %s", cfg.getHistory(),
                    com.chromecide.lowtalk.hytale.presentation.History.keys(), com.chromecide.lowtalk.hytale.presentation.History.DEFAULT.key());
        }
        presentation.setServerDefaults(new com.chromecide.lowtalk.hytale.presentation.Presentation.Defaults(def, cfg.getHideHudDuringDialogue(), history), force);
        presentation.setPackFiles(com.chromecide.lowtalk.hytale.presentation.PackSettings.scan(getLogger()));
    }

    @Override
    public EffectRegistry effects() { return effects; }

    @Override
    public VariableStore store() { return store; }

    /** Per-world prompt bookkeeping for {@link com.chromecide.lowtalk.hytale.NpcHintSystem}. */
    public com.hypixel.hytale.component.ResourceType<
            com.hypixel.hytale.server.core.universe.world.storage.EntityStore,
            com.chromecide.lowtalk.hytale.NpcHintState> getHintStateType() { return hintStateType; }

    @Override
    public HytaleLogger logger() { return getLogger(); }

    @Override
    public List<DialogueListener> listeners() { return listeners; }

    @Override
    public void sessionEnded(DialogueSession session) {
        sessions.removeEnded(session);
    }

    // ---- accessors

    public static LowTalkPlugin get() { return instance; }
    public LowTalkConfig getSettings() { return config.get(); }
    public VariableStore getStore() { return store; }
    public DialogueRegistry getRegistry() { return registry; }
    public com.chromecide.lowtalk.hytale.BlockBindings getBlockBindings() { return blockBindings; }
    public com.chromecide.lowtalk.hytale.PropBindings getPropBindings() { return propBindings; }
    public FunctionRegistry getFunctions() { return functions; }
    public EffectRegistry getEffects() { return effects; }
    public SessionManager getSessions() { return sessions; }
    public List<DialogueListener> getListeners() { return listeners; }
}
