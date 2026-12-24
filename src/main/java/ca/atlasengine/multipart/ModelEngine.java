package ca.atlasengine.multipart;

import com.google.gson.*;
import net.minestom.server.MinecraftServer;
import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.LivingEntity;
import net.minestom.server.entity.Player;
import net.minestom.server.event.EventDispatcher;
import net.minestom.server.event.EventListener;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.entity.EntityAttackEvent;
import net.minestom.server.event.entity.EntityDamageEvent;
import net.minestom.server.event.player.PlayerEntityInteractEvent;
import net.minestom.server.event.player.PlayerPacketEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.item.component.CustomModelData;
import net.minestom.server.network.packet.client.play.ClientInputPacket;
import ca.atlasengine.multipart.animationpack.AnimationRenderPack;
import ca.atlasengine.multipart.animationpack.CpuFallback;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.animations.ParticleEmitterSupport;
import ca.atlasengine.multipart.events.ModelControlEvent;
import ca.atlasengine.multipart.events.ModelDismountEvent;
import ca.atlasengine.multipart.model_bones.BoneEntity;
import ca.atlasengine.multipart.mql.MQLPoint;
import ca.atlasengine.multipart.pack.InMemoryPlayerSettingsStore;
import ca.atlasengine.multipart.pack.PlayerRenderSettings;
import ca.atlasengine.multipart.pack.PlayerSettingsStore;
import ca.atlasengine.multipart.pack.ResourcePackBundle;
import ca.atlasengine.multipart.pack.ShaderPackProfile;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.jspecify.annotations.NonNull;

import java.io.IOException;
import java.io.Reader;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

public class ModelEngine {
    private static final Logger LOGGER = System.getLogger(ModelEngine.class.getName());
    static final Map<String, Point> offsetMappings = new ConcurrentHashMap<>();
    static final Map<String, Point> diffMappings = new ConcurrentHashMap<>();
    static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static volatile RenderMode defaultRenderMode = RenderMode.GPU_ONLY;

    /**
     * Get the default {@link RenderMode} used by models that do not explicitly call
     * {@link GenericModel#setRenderMode(RenderMode)}. Defaults to {@link RenderMode#GPU_ONLY}.
     */
    public static RenderMode getDefaultRenderMode() {
        return defaultRenderMode;
    }

    /**
     * Set the default {@link RenderMode} for newly initialized models.
     *
     * @param mode default render mode (must not be null)
     */
    public static void setDefaultRenderMode(RenderMode mode) {
        defaultRenderMode = Objects.requireNonNull(mode, "Default RenderMode must not be null");
    }

    /** Unmodifiable view of loaded bone pivot offsets, keyed by {@code "<model>/<bone>"}. */
    public static Map<String, Point> getOffsetMappings() {
        return Collections.unmodifiableMap(offsetMappings);
    }

    /** Unmodifiable view of loaded bone diffs, keyed by {@code "<model>/<bone>"}. */
    public static Map<String, Point> getDiffMappings() {
        return Collections.unmodifiableMap(diffMappings);
    }
    private final static Map<String, Map<String, ItemStack>> blockMappings = new ConcurrentHashMap<>();
    private static volatile EventNode<?> registeredEventHandler;
    private static final EventListener<@NonNull PlayerPacketEvent> playerListener = EventListener.of(PlayerPacketEvent.class, event -> {
        if (event.getPacket() instanceof ClientInputPacket packet) {
            Entity ridingEntity = event.getPlayer().getVehicle();

            if (ridingEntity instanceof BoneEntity bone) {
                EventDispatcher.call(new ModelControlEvent(bone.getModel(), packet));
                if (packet.shift()) {
                    EventDispatcher.call(new ModelDismountEvent(bone.getModel(), event.getPlayer()));
                }
            }
        }
    });
    // A hit on a model hitbox (an INTERACTION/BoneEntity) is surfaced as a NORMAL Minestom event on the
    // model's owner entity (see GenericModel#getOwner / ModelEntity) — no custom WSEE events to hook.
    private static final EventListener<@NonNull PlayerEntityInteractEvent> playerInteractListener = EventListener.of(PlayerEntityInteractEvent.class, event -> {
        PlayerEntityInteractEvent ownerInteraction = ownerInteraction(event);
        if (ownerInteraction != null) EventDispatcher.call(ownerInteraction);
    });

    static PlayerEntityInteractEvent ownerInteraction(PlayerEntityInteractEvent event) {
        if (!(event.getTarget() instanceof BoneEntity bone)) return null;
        Entity owner = bone.getModel().getOwner();
        if (owner == null || owner == event.getTarget()) return null;
        return new PlayerEntityInteractEvent(event.getPlayer(), owner, event.getHand(), event.getInteractPosition());
    }
    private static final EventListener<@NonNull EntityAttackEvent> entityAttackListener = EventListener.of(EntityAttackEvent.class, event -> {
        EntityAttackEvent ownerAttack = ownerAttack(event);
        if (ownerAttack != null) EventDispatcher.call(ownerAttack);
    });

    static EntityAttackEvent ownerAttack(EntityAttackEvent event) {
        if (!(event.getTarget() instanceof BoneEntity bone)) return null;
        Entity owner = bone.getModel().getOwner();
        if (owner == null || owner == event.getTarget()) return null;
        return new EntityAttackEvent(event.getEntity(), owner);
    }

    private static final EventListener<@NonNull EntityDamageEvent> entityDamageListener = EventListener.of(EntityDamageEvent.class, event -> {
        if (event.getEntity() instanceof BoneEntity bone) {
            event.setCancelled(true); // the hitbox entity itself never takes damage
            Entity owner = bone.getModel().getOwner();
            if (owner instanceof LivingEntity living && owner != bone) {
                living.damage(event.getDamage()); // re-raises a normal EntityDamageEvent on the owner
            }
        }
    });
    private static Path modelPath;
    private static Material modelMaterial = Material.MAGMA_CREAM;
    private static volatile String soundNamespace = "worldseed";
    private static volatile AnimationRenderPack renderPack;
    private static volatile @Nullable ResourcePackBundle packBundle;
    private static final Set<GenericModelImpl> automaticModels = Collections.newSetFromMap(new WeakHashMap<>());
    private static volatile PlayerSettingsStore defaultSettingsStore = new InMemoryPlayerSettingsStore();
    private static final Map<Instance, PlayerSettingsStore> worldSettingsStores = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<UUID, PlayerRenderSettings> playerSettingsOverrides = new ConcurrentHashMap<>();
    private static volatile @Nullable BiFunction<Player, PlayerRenderSettings, PlayerRenderSettings> settingsOverrideResolver;

    /** Sets the default global {@link PlayerSettingsStore} used when a world has no dedicated store. */
    public static void setSettingsStore(PlayerSettingsStore store) {
        defaultSettingsStore = Objects.requireNonNull(store, "PlayerSettingsStore must not be null");
    }

    /** Returns the default global {@link PlayerSettingsStore}. */
    public static PlayerSettingsStore getSettingsStore() {
        return defaultSettingsStore;
    }

    /**
     * Associates a {@link PlayerSettingsStore} with a specific Minestom world ({@link Instance}).
     * Pass {@code null} to remove the per-world store and fall back to {@link #getSettingsStore()}.
     */
    public static void setSettingsStore(Instance world, @Nullable PlayerSettingsStore store) {
        Objects.requireNonNull(world, "Instance must not be null");
        if (store == null) worldSettingsStores.remove(world);
        else worldSettingsStores.put(world, store);
    }

    /**
     * Returns the {@link PlayerSettingsStore} configured for {@code world}, or the global default
     * store if {@code world} is {@code null} or has no per-world store.
     */
    public static PlayerSettingsStore getSettingsStore(@Nullable Instance world) {
        if (world != null) {
            PlayerSettingsStore worldStore = worldSettingsStores.get(world);
            if (worldStore != null) return worldStore;
        }
        return defaultSettingsStore;
    }

    /**
     * Registers an in-memory runtime override for {@code playerId} that takes precedence over any
     * persisted {@link PlayerSettingsStore} entry without modifying the underlying database.
     */
    public static void overridePlayerSettings(UUID playerId, PlayerRenderSettings override) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        Objects.requireNonNull(override, "override must not be null");
        playerSettingsOverrides.put(playerId, override);
    }

    /** Clears a runtime override previously set with {@link #overridePlayerSettings(UUID, PlayerRenderSettings)}. */
    public static void clearPlayerSettingsOverride(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        playerSettingsOverrides.remove(playerId);
    }

    /** Clears all in-memory player settings overrides (useful in tests). */
    public static void clearAllPlayerSettingsOverrides() {
        playerSettingsOverrides.clear();
    }

    /**
     * Installs an optional programmatic hook that can inspect or override the resolved
     * {@link PlayerRenderSettings} for any player (for example from a proxy header, client brand,
     * permission node, or admin override). Pass {@code null} to remove.
     */
    public static void setSettingsOverrideResolver(
            @Nullable BiFunction<Player, PlayerRenderSettings, PlayerRenderSettings> resolver
    ) {
        settingsOverrideResolver = resolver;
    }

    /**
     * Loads {@link PlayerRenderSettings} for {@code playerId} from {@code world}'s store (or global
     * default), applying any per-UUID override set via {@link #overridePlayerSettings(UUID, PlayerRenderSettings)}.
     */
    public static PlayerRenderSettings getPlayerSettings(UUID playerId, @Nullable Instance world) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        PlayerRenderSettings override = playerSettingsOverrides.get(playerId);
        if (override != null) return override;
        return getSettingsStore(world).load(playerId).orElse(PlayerRenderSettings.unset());
    }

    /** Convenience overload reading from the global default {@link PlayerSettingsStore}. */
    public static PlayerRenderSettings getPlayerSettings(UUID playerId) {
        return getPlayerSettings(playerId, null);
    }

    /**
     * Resolves {@link PlayerRenderSettings} for {@code player} using their current world's
     * {@link PlayerSettingsStore}, any per-UUID override, and the optional
     * {@link #setSettingsOverrideResolver(BiFunction) override resolver}.
     */
    public static PlayerRenderSettings getPlayerSettings(Player player) {
        Objects.requireNonNull(player, "player must not be null");
        PlayerRenderSettings base = getPlayerSettings(player.getUuid(), player.getInstance());
        return applySettingsOverrideResolver(player, base);
    }

    /** Applies the optional {@link #setSettingsOverrideResolver(BiFunction)} to a resolved settings object. */
    public static PlayerRenderSettings applySettingsOverrideResolver(Player player, PlayerRenderSettings base) {
        Objects.requireNonNull(player, "player must not be null");
        Objects.requireNonNull(base, "base must not be null");
        var resolver = settingsOverrideResolver;
        if (resolver != null) {
            PlayerRenderSettings resolved = resolver.apply(player, base);
            if (resolved != null) return resolved;
        }
        return base;
    }

    /**
     * Makes {@code player} watch through {@code camera}, like {@link Player#spectate(Entity)},
     * and keeps GPU-rendered models animating while it does. Use this instead of
     * {@code player.spectate} for cutscenes: the client only updates a GPU model's animation data
     * while something near its camera shows it, and WSEE keeps that next to the player, which a
     * camera elsewhere may not see; the models then freeze on screen. Undo with
     * {@link #stopSpectating(Player)} before removing the camera.
     */
    public static void spectate(Player player, Entity camera) {
        player.spectate(camera);
        ca.atlasengine.multipart.animationpack.RuntimePoseTransport.watchThrough(player, camera);
    }

    /** Ends {@link #spectate(Player, Entity)}. */
    public static void stopSpectating(Player player) {
        player.stopSpectating();
        ca.atlasengine.multipart.animationpack.RuntimePoseTransport.watchThrough(player, null);
    }

    /** Persists {@code settings} for {@code playerId} into {@code world}'s store (or global default). */
    public static void setPlayerSettings(UUID playerId, @Nullable Instance world, PlayerRenderSettings settings) {
        Objects.requireNonNull(playerId, "playerId must not be null");
        Objects.requireNonNull(settings, "settings must not be null");
        getSettingsStore(world).save(playerId, settings);
    }

    /** Persists {@code settings} for {@code player} into their current world's store (or global default). */
    public static void setPlayerSettings(Player player, PlayerRenderSettings settings) {
        Objects.requireNonNull(player, "player must not be null");
        setPlayerSettings(player.getUuid(), player.getInstance(), settings);
    }

    /** Convenience helper that updates only {@code player}'s {@link ShaderPackProfile} and saves it. */
    public static PlayerRenderSettings setPackProfile(Player player, ShaderPackProfile profile) {
        Objects.requireNonNull(profile, "profile must not be null");
        PlayerRenderSettings updated = getPlayerSettings(player).withPackProfile(profile);
        setPlayerSettings(player, updated);
        return updated;
    }

    /** Deletes persisted settings for {@code player} from their current world's store (or global default). */
    public static void deletePlayerSettings(Player player) {
        Objects.requireNonNull(player, "player must not be null");
        getSettingsStore(player.getInstance()).delete(player.getUuid());
    }

    /** Returns the {@link ResourcePackBundle} discovered by {@link #loadPack(Path)} or set via {@link #setPackBundle(ResourcePackBundle)}. */
    public static Optional<ResourcePackBundle> getPackBundle() {
        return Optional.ofNullable(packBundle);
    }

    /** Registers the active {@link ResourcePackBundle} used to resolve per-player resource packs. */
    public static void setPackBundle(@Nullable ResourcePackBundle bundle) {
        packBundle = bundle;
    }

    /** Namespace used for un-namespaced custom sound ids bundled by {@code PackBuilder} (default {@code "worldseed"}). */
    public static String getSoundNamespace() {
        return soundNamespace;
    }

    public static void setSoundNamespace(String namespace) {
        soundNamespace = Objects.requireNonNull(namespace, "Sound namespace must not be null");
    }

    /** True if the optional {@code ParticleEmitter} library is present on the classpath. */
    public static boolean isParticleEmitterAvailable() {
        return ParticleEmitterSupport.isAvailable();
    }

    /**
     * Loads Snowstorm {@code *.particle.json} files (and optional {@code particle_atlas.json}) from
     * {@code directory} into the optional {@code ParticleEmitter} runtime. No-op returning {@code 0}
     * if {@code ParticleEmitter} is not on the classpath.
     */
    public static int loadParticles(Path directory) throws IOException {
        return ParticleEmitterSupport.loadDirectory(directory);
    }

    /**
     * Shares a host server's {@code net.worldseed.particleemitter.runtime.ParticleEffects} instance
     * with WSEE's animation effect playback, or {@code null} to use WSEE's internal instance.
     */
    public static void setParticleEffects(@org.jetbrains.annotations.Nullable Object particleEffects) {
        ParticleEmitterSupport.setRuntime(particleEffects);
    }

    /** Returns the active {@code ParticleEffects} instance, or {@code null} if {@code ParticleEmitter} is absent. */
    public static @org.jetbrains.annotations.Nullable Object getParticleEffects() {
        return ParticleEmitterSupport.getRuntime();
    }

    /** Configure installed rendering assets once, before creating models. Model/animation APIs
     * select their internal backend automatically. Destroy existing automatic models before reload,
     * so two registries cannot lease the same client map IDs at once.
     * The registry does not install a client resource pack or guarantee stall-safe GPU playback. */
    public static synchronized void loadRenderPack(Path index) throws IOException {
        ConfigProblem.checkProperties();
        AnimationRenderPack loaded;
        try {
            loaded=AnimationRenderPack.load(index);
        } catch (IOException | RuntimeException failure) {
            notLoaded(index, failure);
            throw failure;
        }
        if(hasAutomaticModels())throw new IllegalStateException("Destroy automatically rendered models before reloading render assets");
        renderPack=loaded;
    }

    /** Says so in the console too: many servers catch what is thrown here and start without models. */
    private static void notLoaded(Path pack, Exception failure) {
        boolean ours = failure instanceof java.io.FileNotFoundException || failure instanceof IllegalArgumentException || failure instanceof IllegalStateException;
        ConfigProblem.report("The model pack " + pack.toAbsolutePath() + " was not loaded: " + (ours && failure.getMessage() != null ? failure.getMessage() : failure));
    }

    private static boolean hasAutomaticModels() {
        automaticModels.removeIf(model -> !model.hasRenderDriver());
        // Not isEmpty(): for a moment it still counts destroyed models that were just garbage collected.
        return automaticModels.iterator().hasNext();
    }

    /** Disable automatic backend installation for subsequently initialized models. */
    public static synchronized void clearRenderPack() { renderPack = null; }

    static boolean hasRenderAssets(String modelId, double scale) {
        var pack = renderPack;
        return pack != null && pack.supports(modelId, scale);
    }

    /** Tells the console why a model without animations is drawn on the CPU. */
    static void reportCpuFallback(GenericModelImpl model) {
        var pack = renderPack;
        if (pack == null) CpuFallback.noPack();
        else pack.reportUnsupported(model);
    }

    @ApiStatus.Internal
    public static synchronized void installRenderDriver(GenericModelImpl model, AnimationHandlerImpl handler) {
        if (!model.acceptsRenderDriver()) return;
        RenderMode mode = model.getRenderMode();
        if (mode == RenderMode.CPU) return;
        var pack = renderPack;
        if (pack == null) {
            if (mode == RenderMode.GPU_ONLY && model.hasExplicitRenderMode()) {
                String msg = "GPU rendering failed for model '" + model.getId()
                        + "': RenderMode.GPU_ONLY requested, but no render pack is loaded (call ModelEngine.loadRenderPack first)";
                LOGGER.log(Level.ERROR, ConfigProblem.red(msg));
                throw new IllegalStateException(msg);
            }
            CpuFallback.noPack();
            return;
        }
        pack.install(model, handler, mode == RenderMode.GPU_ONLY);
        if (model.hasRenderDriver()) automaticModels.add(model);
    }

    /**
     * Loads everything from one directory, as written by the {@code ca.atlasengine.wsee} Gradle plugin.
     * Call once after {@code MinecraftServer.init()}, before creating models.
     * <ul>
     *   <li>A GPU pack ({@code build/wsee/gpu-pack}, the output of {@code wseeGpuPack} or
     *       {@code tools/build_gpu_pack.py}): loads the mappings, the models and the render pack.</li>
     *   <li>Compiled models only ({@code build/wsee/assets}, the output of {@code wseeCompileModels}
     *       or {@code PackBuilder}): loads the mappings and the models; every model renders on the CPU.</li>
     * </ul>
     *
     * @throws IOException if the directory is neither, or a file in it cannot be read
     */
    public static synchronized void loadPack(Path directory) throws IOException {
        // Checked first: loading the mappings below already replaces the loaded models.
        if (hasAutomaticModels()) throw new IllegalStateException("Destroy GPU-rendered models before loading a pack again");
        ConfigProblem.checkProperties();
        Path index = directory.resolve("render-pack.json");
        Path assets = Files.isRegularFile(index) ? directory.resolve("assets") : directory;
        Path mappings = assets.resolve("model_mappings.json");
        if (!Files.isRegularFile(mappings)) {
            var missing = new java.io.FileNotFoundException("No model pack in " + directory.toAbsolutePath()
                    + ": expected render-pack.json (a GPU pack) or model_mappings.json (compiled models). "
                    + "Build one with ./gradlew wseeGpuPack");
            notLoaded(directory, missing);
            throw missing;
        }
        try {
            loadMappings(mappings, assets.resolve("models"));
        } catch (IOException | RuntimeException failure) {
            notLoaded(directory, failure);
            throw failure;
        }
        if (Files.isRegularFile(index)) loadRenderPack(index);
        else clearRenderPack();
        if (Files.isRegularFile(directory.resolve(ShaderPackProfile.DEFAULT.fileName()))) {
            packBundle = ResourcePackBundle.fromDirectory(directory);
        } else {
            packBundle = null;
        }
        Path particlesDir = Files.isDirectory(assets.resolve("particles"))
                ? assets.resolve("particles") : directory.resolve("particles");
        if (Files.isDirectory(particlesDir)) {
            loadParticles(particlesDir);
        }
    }

    /**
     * Loads the model mappings from a file path. Convenience overload for {@link #loadMappings(Reader, Path)}.
     *
     * @param mappingsFile path to {@code model_mappings.json}
     * @param modelPath    directory containing compiled model subdirectories
     * @throws IOException if {@code mappingsFile} cannot be read
     */
    public static void loadMappings(Path mappingsFile, Path modelPath) throws IOException {
        try (Reader reader = Files.newBufferedReader(mappingsFile, StandardCharsets.UTF_8)) {
            loadMappings(reader, modelPath);
        }
    }

    /**
     * Loads the model from the given path. Assumes the server is already initialized.
     * Call before players receive tick freeze/rate/step controls: the vanilla client clock monitor
     * retains controls from this point, including before models gain viewers. Earlier controls
     * cannot be inferred from Minestom player or instance state.
     *
     * @param mappingsData mappings file created by model parser
     * @param modelPath    path of the models
     */
    public static synchronized void loadMappings(Reader mappingsData, Path modelPath) {
        var globalHandler = MinecraftServer.getGlobalEventHandler();
        if (registeredEventHandler != globalHandler) {
            globalHandler
                    .addListener(playerListener)
                    .addListener(playerInteractListener)
                    .addListener(entityAttackListener)
                    .addListener(entityDamageListener);
            registeredEventHandler = globalHandler;
        }

        JsonObject map = GSON.fromJson(mappingsData, JsonObject.class);
        if (map == null) {
            throw new IllegalArgumentException("Model mappings JSON must be a non-empty object");
        }
        ModelEngine.modelPath = modelPath;
        renderPack = null;

        blockMappings.clear();
        offsetMappings.clear();
        diffMappings.clear();
        ModelLoader.clearCache();

        map.entrySet().forEach(entry -> {
            Map<String, ItemStack> keys = new HashMap<>();

            entry.getValue().getAsJsonObject()
                    .get("id")
                    .getAsJsonObject()
                    .entrySet()
                    .forEach(id -> keys.put(id.getKey(), generateBoneItem(id.getValue().getAsFloat())));

            blockMappings.put(entry.getKey(), Map.copyOf(keys));
            offsetMappings.put(entry.getKey(), getPos(entry.getValue().getAsJsonObject().get("offset")).orElse(Pos.ZERO));
            diffMappings.put(entry.getKey(), getPos(entry.getValue().getAsJsonObject().get("diff")).orElse(Pos.ZERO));
        });
    }

    private static ItemStack generateBoneItem(float model_id) {
        return ItemStack.builder(modelMaterial).set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(
                List.of(model_id),
                List.of(),
                List.of(),
                List.of()
        )).build();
    }

    public static Map<String, ItemStack> getItems(String model, String name) {
        return blockMappings.get(model + "/" + name);
    }

    public static Path getGeoPath(String id) {
        return modelPath().resolve(id).resolve("model.geo.json");
    }

    public static Path getAnimationPath(String id) {
        return modelPath().resolve(id).resolve("model.animation.json");
    }

    private static Path modelPath() {
        Path path = modelPath;
        if (path == null) throw new IllegalStateException("No models are loaded: call ModelEngine.loadPack(...) before creating models");
        return path;
    }

    @ApiStatus.Internal
    public static Optional<Point> getPos(JsonElement pivot) {
        if (pivot == null || !pivot.isJsonArray()) return Optional.empty();
        JsonArray arr = pivot.getAsJsonArray();
        if (arr.size() < 3) return Optional.empty();
        return Optional.of(new Vec(arr.get(0).getAsDouble(), arr.get(1).getAsDouble(), arr.get(2).getAsDouble()));
    }

    @ApiStatus.Internal
    public static Optional<MQLPoint> getMQLPos(JsonElement pivot) {
        return switch (pivot) {
            case JsonObject obj -> Optional.of(new MQLPoint(obj));
            case JsonArray arr -> Optional.of(new MQLPoint(arr));
            case JsonPrimitive prim when prim.isNumber() -> {
                double v = prim.getAsDouble();
                yield Optional.of(new MQLPoint(v, v, v));
            }
            case null, default -> Optional.empty();
        };
    }

    public static Material getModelMaterial() {
        return modelMaterial;
    }

    public static void setModelMaterial(Material modelMaterial) {
        ModelEngine.modelMaterial = modelMaterial;
    }

    @ApiStatus.Internal
    public static Optional<MQLPoint> getMQLPos(JsonArray arr) {
        if (arr == null) return Optional.empty();
        return Optional.of(new MQLPoint(arr));
    }
}
