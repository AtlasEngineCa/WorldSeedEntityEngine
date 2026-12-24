package ca.atlasengine.multipart.animationpack;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import org.jetbrains.annotations.Nullable;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.*;
import java.util.*;

/** Engine-level asset registry. Gameplay code continues using GenericModel and AnimationHandler. */
@org.jetbrains.annotations.ApiStatus.Experimental
public final class AnimationRenderPack {
    private static final Logger LOGGER = System.getLogger(AnimationRenderPack.class.getName());
    private record Entry(RuntimePoseDefinition runtime,RuntimePoseTransport.Pool channels) {}
    private final Map<String,Entry> entries;
    private AnimationRenderPack(Map<String,Entry> entries){this.entries=Map.copyOf(entries);}

    /** Load and validate the complete index before replacing a live registry. Paths are relative to it. */
    public static AnimationRenderPack load(Path index) throws IOException {
        Path directory=index.toAbsolutePath().getParent();
        var entries=new LinkedHashMap<String,Entry>();var mapOwners=new HashMap<Integer,String>();var items=new HashSet<String>();var geometryIds=new HashSet<Integer>();
        JsonObject json = GsonUtil.readObject(index);
        if(GsonUtil.getInt(json,"version",-1)!=1)throw new IllegalArgumentException("Unsupported render-pack index");
        RuntimePoseTransport.SharedPool sharedPool = null;
        if (json.has("shared_map_ids")) {
            var ids = new ArrayList<Integer>();
            for (var el : GsonUtil.getArray(json, "shared_map_ids")) ids.add(el.getAsInt());
            sharedPool = new RuntimePoseTransport.SharedPool(ids);
        }
        JsonArray modelsArray = GsonUtil.getArray(json,"models");
        if (modelsArray == null) throw new IllegalArgumentException("Render-pack index missing models array");
        for (var value : modelsArray) {
            var object = value.getAsJsonObject();
            if (!object.has("runtime_manifest"))
                throw new IllegalArgumentException("Render-pack entry without a runtime manifest: rebuild the GPU pack with this version of WSEE");
            var runtime = RuntimePoseDefinition.load(directory.resolve(GsonUtil.getString(object,"runtime_manifest")));
            String modelId = runtime.modelId();
            if (modelId.isBlank() || !Double.isFinite(runtime.scale()) || runtime.scale() <= 0)
                throw new IllegalArgumentException("Invalid packed model identity or scale");
            if(runtime.nativeGeometryId()!=0 && !geometryIds.add(runtime.nativeGeometryId()))throw new IllegalArgumentException("Duplicate native geometry id across models");
            RuntimePoseTransport.Pool pool;
            {
                var channels=new ArrayList<RuntimePoseTransport.Binding>();
                JsonArray channelArray = GsonUtil.getArray(object,"channels");
                if (channelArray == null) throw new IllegalArgumentException("Runtime render-pack entry missing channels");
                boolean modelShared = GsonUtil.getBoolean(object, "shared_maps", false);
                if (modelShared && sharedPool == null) throw new IllegalArgumentException("Shared model channels require top-level shared_map_ids");
                int sharedBandBytes = GsonUtil.getInt(object, "shared_band_bytes", runtime.nativeBandBytes());
                for (var channel : channelArray) {
                    var c=channel.getAsJsonObject();int map=GsonUtil.getInt(c,"map_id");String item=GsonUtil.getString(c,"item_model");
                    int itemSlot=GsonUtil.getInt(c,"item_slot",-1);
                    int bandOffset=GsonUtil.getInt(c,"band_offset",0);
                    int bandBytes=GsonUtil.getInt(c,"band_bytes",modelShared ? sharedBandBytes : runtime.nativeBandBytes());
                    var extraMapIds = new ArrayList<Integer>();
                    JsonArray extraArr = GsonUtil.getArray(c, "extra_map_ids");
                    if (extraArr != null) for (var id : extraArr) extraMapIds.add(id.getAsInt());
                    if (!modelShared) {
                        String previousOwner=mapOwners.putIfAbsent(map,modelId);
                        if(previousOwner!=null && !previousOwner.equals(modelId))
                            throw new IllegalArgumentException("Duplicate runtime channel across models");
                        for (int eid : extraMapIds) {
                            String prevExtra = mapOwners.putIfAbsent(eid, modelId);
                            if (prevExtra != null && !prevExtra.equals(modelId))
                                throw new IllegalArgumentException("Duplicate runtime channel across models");
                        }
                    }
                    String itemKey = itemSlot >= 0 ? item + "#" + itemSlot : item;
                    if(!items.add(itemKey))
                        throw new IllegalArgumentException("Duplicate runtime channel across models");
                    channels.add(new RuntimePoseTransport.Binding(map,item,GsonUtil.getInt(object,"detail_levels",0),
                            object.has("glow_carrier") && object.get("glow_carrier").getAsBoolean(),bandOffset,bandBytes,itemSlot,extraMapIds));
                }
                if (modelShared) {
                    if (sharedBandBytes <= 0 || sharedBandBytes > RuntimePoseTransport.MAP_BYTES
                            || sharedBandBytes % RuntimePoseTransport.SharedPool.QUARTER_BYTES != 0)
                        throw new IllegalArgumentException("Invalid shared_band_bytes: " + sharedBandBytes);
                    pool = new RuntimePoseTransport.Pool(sharedPool, channels, sharedBandBytes / RuntimePoseTransport.SharedPool.QUARTER_BYTES);
                } else {
                    pool=new RuntimePoseTransport.Pool(channels);
                }
            }
            if(entries.putIfAbsent(modelId,new Entry(runtime,pool))!=null)
                throw new IllegalArgumentException("Duplicate model in render-pack index");
        }
        // Without a fit budget every curve is worked out where it is needed, so that results repeat;
        // only a run that is there to fill the file has both.
        if(ca.atlasengine.multipart.GpuSettings.getFitBudgetMicros()>0 || CurveFile.FILL)CurveFile.open(CurveFile.beside(directory));
        return new AnimationRenderPack(entries);
    }

    public boolean supports(String modelId,double scale) {
        var entry=entries.get(modelId);if(entry==null)return false;
        double ratio=scale/entry.runtime.scale();
        return Double.isFinite(ratio) && Math.abs(ratio)>=1d/256 && Math.abs(ratio)<64;
    }

    /** Called by the animation-handler constructor. Incompatible models
     * retain normal CPU rendering in {@code RenderMode.AUTO} and say so in the log, or log and throw in {@code RenderMode.GPU_ONLY}. */
    public void install(GenericModelImpl model,AnimationHandlerImpl handler) {
        install(model, handler, false);
    }

    public void install(GenericModelImpl model, AnimationHandlerImpl handler, boolean strictGpu) {
        if (!model.acceptsRenderDriver()) return;
        // A handler may be created after the model already has viewers: a ModelEntity subclass
        // creates its handler after its super constructor has joined the instance. Install as if
        // unwatched, then let the driver admit those viewers like any that arrive later.
        var early = List.copyOf(model.getViewers());
        early.forEach(model::removeViewer);
        model.setRenderDriver(null); // The one a destroyed handler left behind.
        try {
            installUnwatched(model, handler, strictGpu);
        } finally {
            early.forEach(model::addViewer);
        }
    }

    private void installUnwatched(GenericModelImpl model, AnimationHandlerImpl handler, boolean strictGpu) {
        var entry = entries.get(model.getId());
        String unsupported = whyUnsupported(model);
        if (unsupported != null) {
            failOrSkip(strictGpu, model, unsupported, entry == null ? CpuFallback.BUILD : CpuFallback.HELP);
            return;
        }
        if (!model.isGlobalRotationInTransform()) {
            failOrSkip(strictGpu, model, "GPU rendering requires globalRotationInTransform(true) before init", CpuFallback.HELP);
            return;
        }
        if (model.getInstance() == null) {
            failOrSkip(strictGpu, model, "Model has no live instance", CpuFallback.HELP);
            return;
        }
        try {
            entry.runtime.validate(model);
        } catch (IllegalArgumentException incompatible) {
            failOrSkip(strictGpu, model, "Runtime geometry mismatch: " + incompatible.getMessage(), CpuFallback.HELP);
            return;
        }
        if (!GpuPoseStreamer.visualBoneNames(model).equals(GpuPoseStreamer.declaredVisualBoneNames(entry.runtime, model))) {
            failOrSkip(strictGpu, model, "Runtime visual bone set does not match compiled manifest", CpuFallback.HELP);
            return;
        }
        // Reserve a GPU channel up front before creating any carrier entities:
        // - In GPU_ONLY: fails immediately when channels are exhausted.
        // - In AUTO: returns cleanly with no render driver so overflowed instances render
        //   on CPU display entities and stay on CPU for their lifetime (no mid-life swap);
        //   newly spawned instances pick up channels freed by destroyed models.
        RuntimePoseTransport reserved = entry.channels.acquire(model.getInstance()).orElse(null);
        if (reserved == null) {
            failOrSkip(strictGpu, model, "No free GPU channel: more copies of this model in this world than its maxInstances (raise it and rebuild the pack, or use RenderMode.AUTO)", CpuFallback.LIMITS);
            return;
        }
        try {
            byte[] staticGeom = entry.runtime.nativeStaticGeometry();
            if (staticGeom != null) {
                reserved.setNativeStaticGeometry(entry.runtime.nativeStaticGeometryOffset(), staticGeom, entry.runtime.nativeExtraStaticGeometries());
            }
            new GpuModelRenderer(model, handler, entry.runtime, reserved, model.getInstance()::getWorldAge);
        } catch (RuntimeException failure) {
            reserved.close();
            model.setRenderDriver(null);
            if (strictGpu) {
                LOGGER.log(Level.ERROR, "GPU rendering failed for model '" + model.getId() + "' during driver setup", failure);
            }
            throw failure;
        }
    }

    private @Nullable String whyUnsupported(GenericModelImpl model) {
        var entry = entries.get(model.getId());
        if (entry == null) return "Model is not present in the loaded GPU render pack (set RenderMode.CPU for CPU-only models)";
        if (!supports(model.getId(), model.getGlobalScale()))
            return "Model scale " + model.getGlobalScale() + " is outside supported GPU pack range (compiled scale " + entry.runtime.scale() + ")";
        return null;
    }

    /** Logs why a model that never asked for animations is drawn on the CPU. */
    public void reportUnsupported(GenericModelImpl model) {
        String reason = whyUnsupported(model);
        if (reason != null) CpuFallback.model(model.getId(), reason, entries.containsKey(model.getId()) ? CpuFallback.HELP : CpuFallback.BUILD);
    }

    private static void failOrSkip(boolean strictGpu, GenericModelImpl model, String reason, String help) {
        if (!strictGpu) {
            CpuFallback.model(model.getId(), reason, help);
            return;
        }
        String msg = "GPU rendering failed for model '" + model.getId() + "' (RenderMode.GPU_ONLY): " + reason + ". See " + help;
        LOGGER.log(Level.ERROR, ca.atlasengine.multipart.ConfigProblem.red(msg));
        throw new IllegalStateException(msg);
    }
}
