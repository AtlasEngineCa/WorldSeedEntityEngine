package ca.atlasengine.gestures;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.PlayerSkin;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelLoader;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.ModelBoneViewable;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.StringReader;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Map;
import java.util.HashMap;

public class EmoteModel extends GenericModelImpl {
    private static final Logger LOGGER = System.getLogger(EmoteModel.class.getName());
    protected static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final JsonObject MODEL_JSON;

    private static final Map<String, Point> BONE_OFFSETS = Map.ofEntries(
            Map.entry("Head", new Vec(0, 0, 0)),
            Map.entry("RightArm", new Vec(75.0 / 64.0, 0, 0)),
            Map.entry("LeftArm", new Vec(-75.0 / 64.0, 0, 0)),
            Map.entry("Body", new Vec(0, 0, 0)),
            Map.entry("RightLeg", new Vec(57.0 / 128.0, 0, 0)),
            Map.entry("LeftLeg", new Vec(-57.0 / 128.0, 0, 0))
    );

    private static final Map<String, Double> VERTICAL_OFFSETS = Map.of(
            "Head", 1.4,
            "RightArm", 1.4,
            "LeftArm", 1.4,
            "Body", 1.4,
            "RightLeg", 0.7,
            "LeftLeg", 0.7
    );

    private static final Map<String, Integer> BONE_TRANSLATIONS = Map.of(
            "Head", 0,
            "RightArm", -1024,
            "LeftArm", -2048,
            "Body", -3072,
            "RightLeg", -4096,
            "LeftLeg", -5120
    );

    static {
        MODEL_JSON = GSON.fromJson(new StringReader(SteveModel.MODEL_STRING), JsonObject.class);
    }

    private final PlayerSkin skin;
    private final Map<String, ProceduralBoneAnimation> vanillaRotations = new HashMap<>();
    private final Map<String, ProceduralBoneAnimation> vanillaTranslations = new HashMap<>();

    public EmoteModel(PlayerSkin skin) {
        this.skin = skin;
        // Player skins render through player-head displays, never through a GPU render pack.
        setRenderMode(RenderMode.CPU);
    }

    @Override
    protected void registerBoneSuppliers() {
        boneSuppliers.put(_ -> true, (info) -> new ModelBoneEmote(info.pivot(), info.name(), info.rotation(), info.model(), BONE_TRANSLATIONS.get(info.name()), VERTICAL_OFFSETS.getOrDefault(info.name(), 0.0), skin));
    }

    @Override
    public String getId() {
        return null;
    }

    @Override
    public void init(@Nullable Instance instance, @NotNull Pos position, float scale) {
        init(instance, position);
    }

    @Override
    public void init(@Nullable Instance instance, @NotNull Pos position) {
        if (isDestroyed()) throw new IllegalStateException("Cannot initialize a destroyed model");
        this.instance = instance;
        bindInstanceLifecycle(instance);
        this.setPosition(position);

        this.setGlobalRotation(position.yaw(), 0);

        try {
            super.loadBones(MODEL_JSON, 1);
        } catch (Exception e) {
            LOGGER.log(Level.ERROR, "Failed to load emote model bones", e);
        }
        applyBrightness();

        for (String boneName : BONE_OFFSETS.keySet()) {
            ModelBone bone = this.parts.get(boneName);
            if (bone instanceof ModelBoneImpl impl) {
                ProceduralBoneAnimation animation = new ProceduralBoneAnimation(boneName, ModelLoader.AnimationType.ROTATION);
                impl.addAnimation(animation);
                vanillaRotations.put(boneName, animation);
                ProceduralBoneAnimation translation = new ProceduralBoneAnimation(boneName, ModelLoader.AnimationType.TRANSLATION);
                impl.addAnimation(translation);
                vanillaTranslations.put(boneName, translation);
            }
        }

        for (ModelBone modelBonePart : this.parts.values()) {
            if (modelBonePart instanceof ModelBoneViewable)
                viewableBones.add((ModelBoneImpl) modelBonePart);

            modelBonePart.spawn(instance, modelBonePart.calculatePosition()).join();
        }

        draw();
    }

    public void setMainHandItem(@NotNull ItemStack item) {
        arm("RightArm").setHeldItem(item);
    }

    public @NotNull ItemStack getMainHandItem() {
        return arm("RightArm").getHeldItem();
    }

    public void setOffHandItem(@NotNull ItemStack item) {
        arm("LeftArm").setHeldItem(item);
    }

    void applyVanillaPose(VanillaPlayerAnimationState state) {
        VanillaPlayerPose.Pose pose = VanillaPlayerPose.pose(state);
        pose.rotations().forEach((bone, rotation) -> {
            ProceduralBoneAnimation animation = vanillaRotations.get(bone);
            // Vanilla ModelPart uses a Y-down basis. Emote and Blockbench animations
            // use the generated display model's Y-up basis, so normalize vanilla input
            // here instead of mirroring every animation at render time.
            if (animation != null) animation.setTransform(new Vec(
                    -rotation.x(), -rotation.y(), rotation.z()));
        });
        pose.translations().forEach((bone, translation) -> {
            ProceduralBoneAnimation animation = vanillaTranslations.get(bone);
            if (animation != null) animation.setTransform(translation);
        });
        draw();
    }

    void clearVanillaPose() {
        vanillaRotations.values().forEach(a -> a.setTransform(Vec.ZERO));
        vanillaTranslations.values().forEach(a -> a.setTransform(Vec.ZERO));
        draw();
    }

    public @NotNull ItemStack getOffHandItem() {
        return arm("LeftArm").getHeldItem();
    }

    private ModelBoneEmote arm(String name) {
        ModelBone bone = this.parts.get(name);
        if (bone instanceof ModelBoneEmote emoteBone) return emoteBone;
        throw new IllegalStateException("Emote model is not initialized: missing " + name);
    }

    @Override
    public Point getDiff(String boneName) {
        // ModelBoneEmote assigns each bone's diff itself.
        return null;
    }

    @Override
    public void setGlobalScale(float scale) {
    }

    @Override
    public Point getOffset(String boneName) {
        return BONE_OFFSETS.getOrDefault(boneName, Vec.ZERO);
    }
}
