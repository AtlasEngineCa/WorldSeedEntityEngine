package ca.atlasengine.multipart.pack;

import ca.atlasengine.multipart.ConfigProblem;
import net.minestom.server.timer.TaskSchedule;
import net.kyori.adventure.resource.ResourcePackStatus;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.builder.Command;
import net.minestom.server.command.builder.arguments.ArgumentType;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.dialog.Dialog;
import net.minestom.server.dialog.DialogAction;
import net.minestom.server.dialog.DialogActionButton;
import net.minestom.server.dialog.DialogAfterAction;
import net.minestom.server.dialog.DialogBody;
import net.minestom.server.dialog.DialogMetadata;
import net.minestom.server.entity.GameMode;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.attribute.Attribute;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent;
import net.minestom.server.event.player.PlayerConfigCustomClickEvent;
import net.minestom.server.event.player.PlayerCustomClickEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerMoveEvent;
import net.minestom.server.event.player.PlayerResourcePackStatusEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerStopFlyingEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.block.Block;
import net.minestom.server.potion.Potion;
import net.minestom.server.potion.PotionEffect;
import net.minestom.server.world.DimensionType;
import ca.atlasengine.multipart.ModelEngine;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Built-in Minecraft 26.4 native dialog, pitch-black floating staging lobby, and {@code /pack}
 * command tooling for letting players choose between the Windows/Linux (NVIDIA/AMD/Intel) and
 * macOS (Apple Silicon) WSEE resource packs.
 *
 * <p>Recommended server integration with the black-screen floating chooser:
 * <pre>{@code
 * ModelEngine.setSettingsStore(lobby, new SqlitePlayerSettingsStore(Path.of("data/settings.db")));
 * var gate = PackChooser.blackScreenGate(
 *         globalEventHandler,
 *         lobby,
 *         spawnPos,
 *         (player, settings, onLoaded) -> packEvent.sendPack(player, settings, onLoaded),
 *         player -> setupPlayerInLobby(player)
 * );
 * commandManager.register(gate.command());
 * }</pre>
 */
public final class PackChooser {
    public static final Key ACTION_DEFAULT = Key.key("worldseed", "pack_select/default");
    public static final Key ACTION_APPLE = Key.key("worldseed", "pack_select/apple");
    /** CPU mode, the legacy pack: no shader pack, models drawn with display entities for this player. */
    public static final Key ACTION_LEGACY = Key.key("worldseed", "pack_select/legacy");
    public static final Pos STAGING_POS = new Pos(0.5, 64.0, 0.5, 0f, 0f);

    private static final TextColor NVIDIA_GREEN = TextColor.color(0x76B900);
    private static final TextColor AMD_RED = TextColor.color(0xEF4444);
    private static final TextColor INTEL_CYAN = TextColor.color(0x38BDF8);
    private static final TextColor APPLE_SILVER = TextColor.color(0xF1F5F9);
    private static final TextColor APPLE_PURPLE = TextColor.color(0xC084FC);
    private static final TextColor BOX_BORDER = TextColor.color(0x475569);
    private static final TextColor MUTED_TEXT = TextColor.color(0x94A3B8);

    private static final Potion INFINITE_BLINDNESS = new Potion(PotionEffect.BLINDNESS, 0, Potion.INFINITE_DURATION, (byte) 0);
    private static final Potion INFINITE_DARKNESS = new Potion(PotionEffect.DARKNESS, 0, Potion.INFINITE_DURATION, (byte) 0);

    private PackChooser() {}

    /**
     * Callback invoked to push a resolved resource pack to a player, notifying {@code onFinished}
     * once the client finishes loading (or fails/declines) so the player can leave the black screen.
     */
    @FunctionalInterface
    public interface PackSender {
        void send(Player player, PlayerRenderSettings settings, Runnable onFinished);

        /**
         * A sender that pushes the pack {@code bundle} {@linkplain ResourcePackBundle#resolve resolves}
         * for the player as a required pack replacing any other, and runs {@code onFinished} once
         * the client has loaded, declined or failed it. Every pack in the bundle needs a download URI: see {@link ResourcePackBundle#withUris}.
         *
         * <pre>{@code
         * ResourcePackBundle bundle = ResourcePackBundle.fromDirectory(Path.of("build/wsee/gpu-pack"))
         *         .withUris(pack -> URI.create("https://cdn.example.com/" + pack.file().getFileName()));
         * PackChooser.blackScreenGate(events, lobby, spawn, PackSender.of(bundle), player -> {});
         * }</pre>
         */
        static PackSender of(ResourcePackBundle bundle) {
            Objects.requireNonNull(bundle, "bundle must not be null");
            return (player, settings, onFinished) -> {
                ResourcePackBundle.PackEntry pack = bundle.resolve(settings);
                if (pack.uri() == null) {
                    String problem = "No download URI for " + pack.file().getFileName()
                            + ": give the bundle its URIs with ResourcePackBundle.withUris";
                    ConfigProblem.report(problem);
                    throw new IllegalStateException(problem);
                }
                AtomicBoolean finished = new AtomicBoolean();
                player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                        .packs(ResourcePackInfo.resourcePackInfo().uri(pack.uri()).hash(pack.sha1()).build())
                        .replace(true)
                        .required(true)
                        .callback((_, status, _) -> {
                            if (status == ResourcePackStatus.FAILED_DOWNLOAD || status == ResourcePackStatus.INVALID_URL)
                                ConfigProblem.report("A player could not download the resource pack from " + pack.uri()
                                        + " (" + status + "). Open that address from outside your network: it has to return "
                                        + pack.file().getFileName() + " as it was built.");
                            else if (status == ResourcePackStatus.FAILED_RELOAD)
                                ConfigProblem.report("A player's client could not load the resource pack " + pack.uri()
                                        + ". Check it with tools/check_shaders_26_4.py, or send this player the pack for CPU rendering.");
                            if (!status.intermediate() && finished.compareAndSet(false, true)) onFinished.run();
                        })
                        .build());
            };
        }
    }

    public static final Component DEFAULT_DIALOG_TITLE =
            Component.text("Choose Graphics Pack", NamedTextColor.WHITE, TextDecoration.BOLD);

    /**
     * Builds the native Minecraft 26.4 modal chooser dialog with color-coded GPU/OS sections
     * and three action buttons (NVIDIA/AMD/Intel, Apple Silicon, CPU mode). Works on vanilla clients with zero resource pack loaded.
     *
     * @param canCloseWithEscape {@code false} for first-time mandatory selection, {@code true} when reopened via {@code /pack}
     */
    public static Dialog createDialog(boolean canCloseWithEscape) {
        return createDialog(canCloseWithEscape, DEFAULT_DIALOG_TITLE);
    }

    /**
     * Builds the chooser dialog with a custom server title (for example, your server's name or localized heading).
     *
     * @param canCloseWithEscape {@code false} for first-time mandatory selection, {@code true} when reopened via {@code /pack}
     * @param title              dialog title component shown at the top of the modal
     */
    public static Dialog createDialog(boolean canCloseWithEscape, Component title) {
        Objects.requireNonNull(title, "title must not be null");
        Component divider = Component.text("──────────────────────────────", BOX_BORDER);

        Component pcCard = Component.empty()
                .append(divider).appendNewline()
                .append(Component.text("NVIDIA", NVIDIA_GREEN, TextDecoration.BOLD))
                .append(Component.text("  ·  ", MUTED_TEXT))
                .append(Component.text("AMD", AMD_RED, TextDecoration.BOLD))
                .append(Component.text("  ·  ", MUTED_TEXT))
                .append(Component.text("Intel", INTEL_CYAN, TextDecoration.BOLD))
                .appendNewline()
                .append(Component.text("Windows & Linux  ·  ", MUTED_TEXT))
                .append(Component.text("Vulkan", NamedTextColor.WHITE))
                .appendNewline()
                .append(divider);

        Component macCard = Component.empty()
                .append(divider).appendNewline()
                .append(Component.text("Apple Silicon", APPLE_SILVER, TextDecoration.BOLD))
                .appendNewline()
                .append(Component.text("M1–M5  ·  ", MUTED_TEXT))
                .append(Component.text("Metal", APPLE_PURPLE))
                .appendNewline()
                .append(divider);

        DialogMetadata metadata = new DialogMetadata(
                title,
                Component.text("Graphics Pack", NamedTextColor.GOLD),
                canCloseWithEscape,
                false,
                DialogAfterAction.CLOSE,
                List.of(
                        new DialogBody.PlainMessage(
                                Component.text("Select the graphics pack for your computer.", NamedTextColor.WHITE),
                                360
                        ),
                        new DialogBody.PlainMessage(pcCard, 360),
                        new DialogBody.PlainMessage(macCard, 360),
                        new DialogBody.PlainMessage(
                                Component.text("Models missing, or the pack won't load? Use CPU mode: it works on "
                                        + "every computer, with lower frame rates in crowds.", MUTED_TEXT),
                                360
                        ),
                        new DialogBody.PlainMessage(
                                Component.text("Saved automatically — use /pack anytime to switch.", MUTED_TEXT),
                                360
                        )
                ),
                List.of()
        );

        DialogActionButton pcButton = new DialogActionButton(
                Component.text("NVIDIA", NVIDIA_GREEN, TextDecoration.BOLD)
                        .append(Component.text(" / ", MUTED_TEXT))
                        .append(Component.text("AMD", AMD_RED, TextDecoration.BOLD))
                        .append(Component.text(" / ", MUTED_TEXT))
                        .append(Component.text("Intel", INTEL_CYAN, TextDecoration.BOLD)),
                Component.text("Windows & Linux · Vulkan", NamedTextColor.GRAY),
                170,
                new DialogAction.Custom(ACTION_DEFAULT, null)
        );

        DialogActionButton macButton = new DialogActionButton(
                Component.text("Apple Silicon", NamedTextColor.WHITE, TextDecoration.BOLD),
                Component.text("macOS (M1–M5) · Metal", NamedTextColor.GRAY),
                170,
                new DialogAction.Custom(ACTION_APPLE, null)
        );

        return new Dialog.MultiAction(metadata, List.of(pcButton, macButton, cpuButton()), null, 2);
    }

    private static DialogActionButton cpuButton() {
        return new DialogActionButton(
                Component.text("CPU mode", NamedTextColor.GRAY, TextDecoration.BOLD),
                Component.text("Works on every computer · no shaders", NamedTextColor.GRAY),
                170,
                new DialogAction.Custom(ACTION_LEGACY, null)
        );
    }

    /** Tells a player that their client could not load the shader pack, and offers CPU mode or another try. */
    public static void openLoadFailed(Player player, ShaderPackProfile profile) {
        Objects.requireNonNull(player, "player must not be null");
        player.showDialog(createLoadFailedDialog(profile));
    }

    static Dialog createLoadFailedDialog(ShaderPackProfile profile) {
        DialogMetadata metadata = new DialogMetadata(
                Component.text("The graphics pack didn't load", NamedTextColor.WHITE, TextDecoration.BOLD),
                Component.text("Graphics Pack", NamedTextColor.GOLD),
                true,
                false,
                DialogAfterAction.CLOSE,
                List.of(new DialogBody.PlainMessage(
                        Component.text("Your graphics driver may not support it. In CPU mode you see every "
                                + "model, with lower frame rates in crowds.", NamedTextColor.WHITE),
                        360
                )),
                List.of()
        );
        DialogActionButton retry = new DialogActionButton(
                Component.text("Try again", NamedTextColor.WHITE, TextDecoration.BOLD),
                Component.text("Loads the same pack once more", NamedTextColor.GRAY),
                170,
                new DialogAction.Custom(profile == ShaderPackProfile.APPLE ? ACTION_APPLE : ACTION_DEFAULT, null)
        );
        return new Dialog.MultiAction(metadata, List.of(cpuButton(), retry), null, 2);
    }

    /**
     * Opens the pack chooser dialog for {@code player}.
     *
     * @param canCloseWithEscape whether pressing Escape dismisses the dialog without choosing
     */
    public static void openChooser(Player player, boolean canCloseWithEscape) {
        openChooser(player, canCloseWithEscape, DEFAULT_DIALOG_TITLE);
    }

    /**
     * Opens the pack chooser dialog with a custom title for {@code player}.
     */
    public static void openChooser(Player player, boolean canCloseWithEscape, Component title) {
        Objects.requireNonNull(player, "player must not be null");
        player.showDialog(createDialog(canCloseWithEscape, title));
    }

    /**
     * Creates a reusable pitch-black void staging instance with empty air chunks and midnight clock.
     */
    public static InstanceContainer createVoidStagingInstance() {
        InstanceContainer staging = MinecraftServer.getInstanceManager().createInstanceContainer(DimensionType.THE_END);
        staging.setGenerator(unit -> unit.modifier().fill(Block.AIR));
        staging.setTime(18000);
        staging.defaultClock().pause();
        staging.loadChunk(0, 0).join();
        return staging;
    }

    /**
     * Installs the full pitch-black floating pack-chooser gate in front of {@code targetWorld}.
     *
     * <ul>
     *   <li>First-time players (no saved {@link PlayerRenderSettings} in {@code targetWorld}'s
     *       {@link PlayerSettingsStore}) spawn into a pitch-black void, floating and unable to move,
     *       with NO resource pack loaded yet, and immediately see the chooser dialog.</li>
     *   <li>After choosing, their settings are saved to {@code targetWorld}'s store, the matching
     *       pack is pushed while still on the black screen, and once loaded they are unfrozen and
     *       transferred cleanly into {@code targetWorld} at {@code targetSpawn}.</li>
     *   <li>Returning players (or players with an API override) skip the black-screen chooser,
     *       enter {@code targetWorld} directly, and receive their resolved pack automatically.</li>
     * </ul>
     */
    public static BlackScreenGate blackScreenGate(
            EventNode<? super Event> events,
            Instance targetWorld,
            Pos targetSpawn,
            PackSender packSender,
            Consumer<Player> onEnteredTargetWorld
    ) {
        return new BlackScreenGate(events, targetWorld, targetSpawn, packSender, onEnteredTargetWorld, true);
    }

    /**
     * Overload allowing servers to disable the chooser when only a single pack variant is loaded
     * (for example CPU-only fallback mode).
     */
    public static BlackScreenGate blackScreenGate(
            EventNode<? super Event> events,
            Instance targetWorld,
            Pos targetSpawn,
            PackSender packSender,
            Consumer<Player> onEnteredTargetWorld,
            boolean chooserEnabled
    ) {
        return new BlackScreenGate(events, targetWorld, targetSpawn, packSender, onEnteredTargetWorld, chooserEnabled);
    }

    /**
     * Lightweight helper (without a void staging instance) that checks {@link ModelEngine#getPlayerSettings(Player)}
     * and either sends the saved pack or opens the chooser dialog in place.
     */
    public static boolean promptOrApply(Player player, BiConsumer<Player, PlayerRenderSettings> onPackSelected) {
        Objects.requireNonNull(player, "player must not be null");
        Objects.requireNonNull(onPackSelected, "onPackSelected must not be null");
        PlayerRenderSettings settings = ModelEngine.getPlayerSettings(player);
        if (settings.hasChosenPack()) {
            onPackSelected.accept(player, settings);
            return true;
        }
        openChooser(player, false);
        return false;
    }

    /**
     * Registers the listeners of the dialogs on {@code events}, for servers not using {@link BlackScreenGate}.
     * A player whose client could not load the shader pack is offered CPU mode.
     */
    public static void install(EventNode<? super Event> events, BiConsumer<Player, PlayerRenderSettings> onPackSelected) {
        Objects.requireNonNull(events, "events must not be null");
        Objects.requireNonNull(onPackSelected, "onPackSelected must not be null");

        events.addListener(PlayerCustomClickEvent.class, event ->
                handleClick(event.getPlayer(), event.getKey(), event.getPlayer().getInstance(), onPackSelected));
        events.addListener(PlayerConfigCustomClickEvent.class, event ->
                handleClick(event.getPlayer(), event.getKey(), event.getPlayer().getInstance(), onPackSelected));
        onLoadFailed(events, player -> resolveEffective(player, player.getInstance()), (player, settings) -> openLoadFailed(player, settings.packProfile()));
    }

    /** Runs {@code ask} for every player whose client could not load the shader pack. */
    private static void onLoadFailed(EventNode<? super Event> events, Function<Player, PlayerRenderSettings> settings, BiConsumer<Player, PlayerRenderSettings> ask) {
        events.addListener(PlayerResourcePackStatusEvent.class, event -> {
            Player player = event.getPlayer();
            if (event.getStatus() != ResourcePackStatus.FAILED_RELOAD || !settings.apply(player).gpuEnabled()) return;
            // Entering a world closes dialogs, so ask once that is over.
            player.scheduler().buildTask(() -> ask.accept(player, settings.apply(player))).delay(TaskSchedule.tick(20)).schedule();
        });
    }

    /**
     * Processes a dialog button click key. Exposed for tests and custom event routing.
     */
    public static boolean handleClick(
            Player player,
            Key key,
            @Nullable Instance settingsWorld,
            BiConsumer<Player, PlayerRenderSettings> onPackSelected
    ) {
        if (ACTION_DEFAULT.equals(key)) selectAndApply(player, settingsWorld, ShaderPackProfile.DEFAULT, onPackSelected);
        else if (ACTION_APPLE.equals(key)) selectAndApply(player, settingsWorld, ShaderPackProfile.APPLE, onPackSelected);
        else if (ACTION_LEGACY.equals(key)) selectLegacyAndApply(player, settingsWorld, onPackSelected);
        else return false;
        return true;
    }

    /**
     * Saves {@code profile} into the player's {@link PlayerRenderSettings} in {@code settingsWorld}'s
     * store, closes the dialog, and invokes {@code onPackSelected} with the effective settings.
     * Choosing a shader pack also leaves legacy mode.
     */
    public static PlayerRenderSettings selectAndApply(
            Player player,
            @Nullable Instance settingsWorld,
            ShaderPackProfile profile,
            BiConsumer<Player, PlayerRenderSettings> onPackSelected
    ) {
        Objects.requireNonNull(profile, "profile must not be null");
        return save(player, settingsWorld, profile, true, profile.displayName(), onPackSelected);
    }

    /**
     * Saves the legacy choice: {@link PlayerRenderSettings#gpuEnabled()} becomes {@code false}, so
     * the player is sent the bundle's CPU pack and sees every model as display entities. For
     * clients on the OpenGL backend and computers that load the shader pack too slowly.
     */
    public static PlayerRenderSettings selectLegacyAndApply(
            Player player,
            @Nullable Instance settingsWorld,
            BiConsumer<Player, PlayerRenderSettings> onPackSelected
    ) {
        return save(player, settingsWorld, ShaderPackProfile.DEFAULT, false, "CPU mode (no shader pack)", onPackSelected);
    }

    private static PlayerRenderSettings save(
            Player player,
            @Nullable Instance settingsWorld,
            ShaderPackProfile profile,
            boolean gpuEnabled,
            String label,
            BiConsumer<Player, PlayerRenderSettings> onPackSelected
    ) {
        Objects.requireNonNull(player, "player must not be null");
        Objects.requireNonNull(onPackSelected, "onPackSelected must not be null");

        PlayerRenderSettings current = ModelEngine.getPlayerSettings(player.getUuid(), settingsWorld);
        ModelEngine.setPlayerSettings(player.getUuid(), settingsWorld,
                current.withPackProfile(profile).withGpuEnabled(gpuEnabled));
        PlayerRenderSettings effective = resolveEffective(player, settingsWorld);
        player.closeDialog();
        player.sendMessage(Component.text("Selected graphics pack: ", NamedTextColor.GRAY)
                .append(Component.text(label, NamedTextColor.GREEN))
                .append(Component.text(" (saved — use /pack to change anytime)", NamedTextColor.DARK_GRAY)));
        onPackSelected.accept(player, effective);
        return effective;
    }

    /**
     * Creates a standalone {@code /pack} Minestom command (for servers not using {@link BlackScreenGate}).
     */
    public static Command command(BiConsumer<Player, PlayerRenderSettings> onPackSelected) {
        Objects.requireNonNull(onPackSelected, "onPackSelected must not be null");
        return buildCommand(null, (player, settings, _) -> onPackSelected.accept(player, settings), player -> openChooser(player, true), player -> openChooser(player, false));
    }

    private static PlayerRenderSettings resolveEffective(Player player, @Nullable Instance world) {
        PlayerRenderSettings base = ModelEngine.getPlayerSettings(player.getUuid(), world);
        return ModelEngine.applySettingsOverrideResolver(player, base);
    }

    private static Command buildCommand(
            @Nullable Instance settingsWorld,
            PackSender packSender,
            Consumer<Player> onOpen,
            Consumer<Player> onReset
    ) {
        Command cmd = new Command("pack", "wseepack");
        cmd.setDefaultExecutor((sender, _) -> {
            if (sender instanceof Player player) {
                onOpen.accept(player);
            } else {
                sender.sendMessage(Component.text("Only players can open the graphics pack chooser.", NamedTextColor.RED));
            }
        });

        var arg = ArgumentType.Word("profile").from("default", "nvidia", "amd", "intel", "mac", "apple", "cpu", "legacy", "opengl", "reset");
        cmd.addSyntax((sender, context) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(Component.text("Only players can change their graphics pack.", NamedTextColor.RED));
                return;
            }
            String choice = context.get(arg);
            Instance world = settingsWorld != null ? settingsWorld : player.getInstance();
            if ("reset".equalsIgnoreCase(choice)) {
                ModelEngine.getSettingsStore(world).delete(player.getUuid());
                ModelEngine.clearPlayerSettingsOverride(player.getUuid());
                player.sendMessage(Component.text("Cleared saved graphics pack setting.", NamedTextColor.YELLOW));
                onReset.accept(player);
                return;
            }
            if ("cpu".equalsIgnoreCase(choice) || "legacy".equalsIgnoreCase(choice) || "opengl".equalsIgnoreCase(choice)) {
                selectLegacyAndApply(player, world, (p, settings) -> packSender.send(p, settings, () -> {}));
                return;
            }
            var parsed = ShaderPackProfile.parse(choice);
            if (parsed.isEmpty()) {
                player.sendMessage(Component.text("Usage: /pack [default|nvidia|amd|intel|mac|apple|cpu|reset]", NamedTextColor.RED));
                return;
            }
            selectAndApply(player, world, parsed.get(), (p, settings) -> packSender.send(p, settings, () -> {}));
        }, arg);
        return cmd;
    }

    /**
     * Manages the pitch-black void staging instance, player freeze state, dialog selection,
     * pack loading transition, and smooth handoff into the target world.
     */
    public static final class BlackScreenGate {
        private record SavedAttributes(GameMode gameMode, boolean allowFlying, boolean flying,
                                       double moveSpeed, double flySpeed, double jumpStrength) {}

        private final InstanceContainer stagingInstance;
        private final Instance targetWorld;
        private final Pos targetSpawn;
        private final PackSender packSender;
        private final Consumer<Player> onEnteredTargetWorld;
        private final boolean chooserEnabled;
        private final Set<UUID> stagedPlayers = ConcurrentHashMap.newKeySet();
        private final Set<UUID> deliveredPlayers = ConcurrentHashMap.newKeySet();
        private final Map<UUID, SavedAttributes> savedAttributes = new ConcurrentHashMap<>();
        private volatile SettingsScreen screen = dialogs(DEFAULT_DIALOG_TITLE);

        /** The built-in dialogs. Their buttons come back as click events, see {@link #handleDialogAction}. */
        private static SettingsScreen dialogs(Component title) {
            return (player, current, reason, _) -> player.showDialog(reason == SettingsScreen.Reason.LOAD_FAILED
                    ? createLoadFailedDialog(current.packProfile()) : createDialog(reason == SettingsScreen.Reason.COMMAND, title));
        }

        /** Changes the title of the built-in dialog, for example to your server's name. */
        public BlackScreenGate withDialogTitle(Component title) {
            return withScreen(dialogs(Objects.requireNonNull(title, "title must not be null")));
        }

        /** Shows a screen of your own instead of the built-in dialogs. */
        public BlackScreenGate withScreen(SettingsScreen screen) {
            this.screen = Objects.requireNonNull(screen, "screen must not be null");
            return this;
        }

        private void ask(Player player, SettingsScreen.Reason reason) {
            screen.open(player, resolveEffective(player, targetWorld), reason, chosen -> {
                PlayerRenderSettings settings = chosen.withPackProfile(chosen.effectiveProfile());
                MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                    if (!player.isOnline()) return;
                    ModelEngine.setPlayerSettings(player.getUuid(), targetWorld, settings);
                    deliver(player, resolveEffective(player, targetWorld));
                });
            });
        }

        /** Sends the pack, and lets a player on the black screen in once it has loaded. */
        private void deliver(Player player, PlayerRenderSettings settings) {
            packSender.send(player, settings, stagedPlayers.contains(player.getUuid()) ? () -> releaseToTargetWorld(player) : () -> {});
        }

        BlackScreenGate(
                EventNode<? super Event> events,
                Instance targetWorld,
                Pos targetSpawn,
                PackSender packSender,
                Consumer<Player> onEnteredTargetWorld,
                boolean chooserEnabled
        ) {
            this.targetWorld = Objects.requireNonNull(targetWorld, "targetWorld must not be null");
            this.targetSpawn = Objects.requireNonNull(targetSpawn, "targetSpawn must not be null");
            this.packSender = Objects.requireNonNull(packSender, "packSender must not be null");
            this.onEnteredTargetWorld = Objects.requireNonNull(onEnteredTargetWorld, "onEnteredTargetWorld must not be null");
            this.chooserEnabled = chooserEnabled;
            this.stagingInstance = createVoidStagingInstance();

            hookEvents(Objects.requireNonNull(events, "events must not be null"));
        }

        private void hookEvents(EventNode<? super Event> events) {
            events.addListener(AsyncPlayerConfigurationEvent.class, event -> {
                Player player = event.getPlayer();
                PlayerRenderSettings settings = resolveEffective(player, targetWorld);
                if (chooserEnabled && !settings.hasChosenPack()) {
                    stagedPlayers.add(player.getUuid());
                    player.setRespawnPoint(STAGING_POS);
                    event.setSpawningInstance(stagingInstance);
                } else {
                    stagedPlayers.remove(player.getUuid());
                    player.setRespawnPoint(targetSpawn);
                    event.setSpawningInstance(targetWorld);
                }
            });

            events.addListener(PlayerSpawnEvent.class, event -> {
                Player player = event.getPlayer();
                if (event.getSpawnInstance() == stagingInstance) {
                    freezeInVoid(player);
                    ask(player, SettingsScreen.Reason.JOIN);
                } else if (event.getSpawnInstance() == targetWorld) {
                    boolean firstEntry = deliveredPlayers.add(player.getUuid());
                    if (firstEntry) {
                        // Returning player (already had saved settings) or single-pack mode:
                        // send their resolved pack if they didn't just load it from staging.
                        if (event.isFirstSpawn()) {
                            PlayerRenderSettings settings = resolveEffective(player, targetWorld);
                            packSender.send(player, settings, () -> {});
                        }
                        onEnteredTargetWorld.accept(player);
                    }
                }
            });

            events.addListener(PlayerMoveEvent.class, event -> {
                Player player = event.getPlayer();
                if (stagedPlayers.contains(player.getUuid())) {
                    event.setCancelled(true);
                    event.setNewPosition(STAGING_POS);
                }
            });

            events.addListener(PlayerStopFlyingEvent.class, event -> {
                Player player = event.getPlayer();
                if (stagedPlayers.contains(player.getUuid())) {
                    player.setAllowFlying(true);
                    player.setFlying(true);
                }
            });

            events.addListener(PlayerCustomClickEvent.class, event ->
                    handleDialogAction(event.getPlayer(), event.getKey()));
            events.addListener(PlayerConfigCustomClickEvent.class, event ->
                    handleDialogAction(event.getPlayer(), event.getKey()));
            onLoadFailed(events, player -> resolveEffective(player, targetWorld), (player, _) -> ask(player, SettingsScreen.Reason.LOAD_FAILED));

            events.addListener(PlayerDisconnectEvent.class, event -> {
                UUID id = event.getPlayer().getUuid();
                stagedPlayers.remove(id);
                deliveredPlayers.remove(id);
                savedAttributes.remove(id);
            });
        }

        private void handleDialogAction(Player player, Key key) {
            handleClick(player, key, targetWorld, (p, effective) -> {
                if (stagedPlayers.contains(p.getUuid())) {
                    // In chat, not as a title: the client's own loading screen follows within a moment, so a title only flashes.
                    p.sendMessage(Component.text(effective.gpuEnabled() ? "Loading graphics pack: " + effective.effectiveProfile().displayName() : "Loading CPU mode", NamedTextColor.GRAY));
                }
                deliver(p, effective);
            });
        }

        /** Freezes {@code player} floating motionless inside the pitch-black void staging screen. */
        public void freezeInVoid(Player player) {
            UUID id = player.getUuid();
            stagedPlayers.add(id);
            savedAttributes.computeIfAbsent(id, _ -> new SavedAttributes(
                    player.getGameMode(),
                    player.isAllowFlying(),
                    player.isFlying(),
                    player.getAttribute(Attribute.MOVEMENT_SPEED).getBaseValue(),
                    player.getAttribute(Attribute.FLYING_SPEED).getBaseValue(),
                    player.getAttribute(Attribute.JUMP_STRENGTH).getBaseValue()
            ));
            // SPECTATOR hides hotbar, health, armor, and hunger bars for a pure pitch-black screen.
            player.setGameMode(GameMode.SPECTATOR);
            player.setAllowFlying(true);
            player.setFlying(true);
            player.setNoGravity(true);
            player.setInvisible(true);
            player.getAttribute(Attribute.MOVEMENT_SPEED).setBaseValue(0.0);
            player.getAttribute(Attribute.FLYING_SPEED).setBaseValue(0.0);
            player.getAttribute(Attribute.JUMP_STRENGTH).setBaseValue(0.0);
            player.addEffect(INFINITE_BLINDNESS);
            player.addEffect(INFINITE_DARKNESS);
        }

        /**
         * Unfreezes {@code player} and restores the game mode, flight, movement, visibility and
         * vision they had before {@link #freezeInVoid}.
         */
        public void unfreeze(Player player) {
            UUID id = player.getUuid();
            stagedPlayers.remove(id);
            player.removeEffect(PotionEffect.BLINDNESS);
            player.removeEffect(PotionEffect.DARKNESS);
            player.setNoGravity(false);
            player.setInvisible(false);
            SavedAttributes prev = savedAttributes.remove(id);
            if (prev != null) {
                player.setGameMode(prev.gameMode());
                player.setAllowFlying(prev.allowFlying());
                player.setFlying(prev.flying());
                player.getAttribute(Attribute.MOVEMENT_SPEED).setBaseValue(prev.moveSpeed());
                player.getAttribute(Attribute.FLYING_SPEED).setBaseValue(prev.flySpeed());
                player.getAttribute(Attribute.JUMP_STRENGTH).setBaseValue(prev.jumpStrength());
            }
        }

        /** Moves a staged player out of the black-screen void into the target world. */
        public void releaseToTargetWorld(Player player) {
            if (!player.isOnline()) return;
            MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                if (!player.isOnline()) return;
                unfreeze(player);
                player.clearTitle();
                player.setRespawnPoint(targetSpawn);
                if (player.getInstance() != targetWorld) {
                    player.setInstance(targetWorld, targetSpawn);
                } else if (deliveredPlayers.add(player.getUuid())) {
                    onEnteredTargetWorld.accept(player);
                }
            });
        }

        /** Sends a player back into the black-screen floating chooser (used by {@code /pack reset}). */
        public void returnToChooser(Player player) {
            deliveredPlayers.remove(player.getUuid());
            stagedPlayers.add(player.getUuid());
            if (player.getInstance() != stagingInstance) {
                player.setInstance(stagingInstance, STAGING_POS);
            } else {
                freezeInVoid(player);
                ask(player, SettingsScreen.Reason.JOIN);
            }
        }

        /** Returns the ready-to-register {@code /pack} command wired to this gate. */
        public Command command() {
            return buildCommand(targetWorld, packSender, player -> ask(player, SettingsScreen.Reason.COMMAND), this::returnToChooser);
        }

        /** Returns {@code true} if {@code playerId} is currently frozen in the black-screen chooser. */
        public boolean isStaged(UUID playerId) {
            return stagedPlayers.contains(playerId);
        }

        /** Returns the pitch-black void staging instance. */
        public InstanceContainer stagingInstance() {
            return stagingInstance;
        }
    }
}
