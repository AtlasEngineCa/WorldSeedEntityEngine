package ca.atlasengine.multipart.animationpack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.animations.BoneAnimation;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import org.jetbrains.annotations.ApiStatus;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * What one model's runtime manifest tells the server. Bone order is part of the wire format.
 *
 * @param nativeHierarchyDepth         deepest bone chain the pack's shader was compiled for
 * @param nativeExpressions            programs compiled into the shader; a curve names one by its index
 * @param committedFloorTicks          the shader never plays further back than this from the newest tick
 * @param nativeRootTranslationExponent largest power of two the root's position may be scaled by
 * @param nativeGeometryId             number the shader recognises the model by; 0 in a pack of one model
 * @param nativeBandBytes              part of a map that belongs to one instance
 * @param nativeDenseSlotBytes         size of one curve in that part
 * @param nativeStaticGeometry         mesh and texture stored in the map behind the band, or null
 * @param nativeSampledExpressions     the pack has no programs: send procedural motion as sampled curves
 */
@ApiStatus.Experimental
public record RuntimePoseDefinition(String modelId, double scale, List<RuntimePoseWindow.Bone> bones, Map<String,Point> offsets, byte[] palette,
                                    int nativeHierarchyDepth, List<String> nativeExpressions, int committedFloorTicks,
                                    int nativeRootTranslationExponent, int nativeGeometryId, int nativeBandBytes, int nativeDenseSlotBytes,
                                    byte[] nativeStaticGeometry, int nativeStaticGeometryOffset, List<byte[]> nativeExtraStaticGeometries,
                                    boolean nativeSampledExpressions) {
    /** Largest playback buffer the orbit clock's shader guard is generated for. */
    public static final int MAX_PLAYBACK_LAG_TICKS = 4;
    /** Parts of the map format that every pack of this version has, and that the server always writes. */
    private static final List<String> REQUIRED = List.of("native_progress", "native_appearance", "native_root", "native_root_track",
            "native_orbit_clock", "native_outline", "native_bone_glow", "compact_native_pose", "dense_native_history", "sparse_native_pose",
            "bounded_native_pose", "extended_native_rig", "indexed_native_pose", "packed_native_samples", "piecewise_native_pose",
            "piecewise_header_table", "native_fractional_steps");

    public RuntimePoseDefinition {
        Objects.requireNonNull(modelId);
        bones = List.copyOf(bones);
        offsets = Map.copyOf(offsets);
        palette = palette.clone();
        nativeExpressions = List.copyOf(nativeExpressions);
        nativeStaticGeometry = nativeStaticGeometry == null ? null : nativeStaticGeometry.clone();
        nativeExtraStaticGeometries = nativeExtraStaticGeometries.stream().map(byte[]::clone).toList();
        if (nativeExpressions.size() > 16384 || new HashSet<>(nativeExpressions).size() != nativeExpressions.size())
            throw new IllegalArgumentException("Invalid expression catalog");
        if (nativeGeometryId < 0 || nativeGeometryId > 16383) throw new IllegalArgumentException("Invalid native geometry id");
        if (committedFloorTicks < 2 || committedFloorTicks > MAX_PLAYBACK_LAG_TICKS + 1)
            throw new IllegalArgumentException("The committed floor must be the playback lag plus one tick");
        if (nativeRootTranslationExponent < 0 || nativeRootTranslationExponent > NativeRootFrame.MAX_TRANSLATION_EXPONENT)
            throw new IllegalArgumentException("Invalid native root translation capability");
        if (nativeHierarchyDepth < 1 || nativeHierarchyDepth > RuntimePoseWindow.MAX_NATIVE_BONES)
            throw new IllegalArgumentException("Invalid compiled hierarchy depth");
        if (!Double.isFinite(scale) || scale <= 0 || bones.isEmpty() || bones.size() > RuntimePoseWindow.MAX_NATIVE_BONES)
            throw new IllegalArgumentException("Invalid runtime rig dimensions");
        validateLayout(bones.size(), nativeBandBytes, nativeDenseSlotBytes, nativeStaticGeometry, nativeStaticGeometryOffset, nativeExtraStaticGeometries);
        if (palette.length != 128) throw new IllegalArgumentException("Expected 128 palette digits");
        if (nativeGeometryId != 0 && palette[nativeGeometryId & 127] == 50 && palette[nativeGeometryId >>> 7] == 122)
            throw new IllegalArgumentException("Geometry id collides with the signature of a map without one");
        var digits = new HashSet<Byte>();
        for (byte digit : palette) if (!digits.add(digit)) throw new IllegalArgumentException("Duplicate palette digit");
        validateHierarchy(bones, offsets, nativeHierarchyDepth);
    }

    private static void validateLayout(int bones, int band, int slot, byte[] geometry, int offset, List<byte[]> extraGeometries) {
        if (band <= 0 || band > RuntimePoseTransport.MAP_BYTES || band % 128 != 0) throw new IllegalArgumentException("Invalid native band size");
        if (!NativePoseStream.DENSE_SLOT_SIZES.contains(slot)) throw new IllegalArgumentException("Invalid native dense slot size");
        int minimumHistory = band < RuntimePoseTransport.MAP_BYTES ? 4 * slot : 6 * RuntimePoseTransport.SLOT_BYTES;
        if (NativeBoneGlow.offset(bones, band) < minimumHistory) throw new IllegalArgumentException("The band leaves too little room for curves");
        if (geometry == null) {
            if (offset != 0 || !extraGeometries.isEmpty()) throw new IllegalArgumentException("Static geometry offset requires static geometry data");
            return;
        }
        if (offset < band || offset % 128 != 0) throw new IllegalArgumentException("Invalid native static geometry layout");
        var all = new ArrayList<>(extraGeometries);
        all.add(geometry);
        for (byte[] each : all)
            if (each.length == 0 || each.length % 128 != 0 || offset + each.length > RuntimePoseTransport.MAP_BYTES)
                throw new IllegalArgumentException("Invalid native static geometry layout");
    }

    private static void validateHierarchy(List<RuntimePoseWindow.Bone> bones, Map<String,Point> offsets, int maximumDepth) {
        var parents = new HashMap<String,String>();
        for (var bone : bones) {
            if (parents.containsKey(bone.name()) || !offsets.containsKey(bone.name())) throw new IllegalArgumentException("Invalid bone binding");
            parents.put(bone.name(), bone.parent());
        }
        for (var bone : bones) {
            int depth = 1;
            for (String parent = bone.parent(); parent != null; parent = parents.get(parent)) {
                if (!parents.containsKey(parent)) throw new IllegalArgumentException("Missing parent");
                if (++depth > maximumDepth) throw new IllegalArgumentException("Runtime hierarchy is cyclic or deeper than the compiled shader");
            }
        }
    }

    @Override public byte[] palette() { return palette.clone(); }
    @Override public byte[] nativeStaticGeometry() { return nativeStaticGeometry == null ? null : nativeStaticGeometry.clone(); }
    @Override public List<byte[]> nativeExtraStaticGeometries() { return nativeExtraStaticGeometries.stream().map(byte[]::clone).toList(); }

    /**
     * Ticks the client plays behind the newest committed pose. The clock target is interpolated
     * over this many ticks, so playback keeps moving through a packet that arrives this late.
     * The pack's committed floor is always one tick longer, which is how it is negotiated.
     */
    public int playbackLagTicks() { return committedFloorTicks - 1; }

    public static RuntimePoseDefinition load(Path file) throws IOException {
        JsonObject json = GsonUtil.readObject(file);
        if (GsonUtil.getInt(json, "version") != 1) throw new IllegalArgumentException("Unsupported runtime protocol");
        String modelId = GsonUtil.getString(json, "model_id");
        int floor = GsonUtil.getInt(json, "native_committed_floor_ticks", 0);
        if (floor < 2 || !REQUIRED.stream().allMatch(name -> GsonUtil.getBoolean(json, name, false)))
            throw new IllegalArgumentException("Render pack for '" + modelId + "' was built by another version of WSEE: rebuild it");
        var bones = new ArrayList<RuntimePoseWindow.Bone>();
        var offsets = new LinkedHashMap<String,Point>();
        JsonArray boneArray = GsonUtil.getArray(json, "bones");
        if (boneArray == null) throw new IllegalArgumentException("Missing runtime bones");
        for (var entry : boneArray) {
            var bone = entry.getAsJsonObject();
            String name = GsonUtil.getString(bone, "name");
            JsonArray probeArray = GsonUtil.getArray(bone, "probes");
            if (probeArray == null) throw new IllegalArgumentException("Missing bone probes: " + name);
            var probes = new ArrayList<Point>(probeArray.size());
            for (JsonElement probe : probeArray) probes.add(point(probe.getAsJsonArray()));
            String parent = GsonUtil.isNull(bone, "parent") ? null : GsonUtil.getString(bone, "parent");
            bones.add(new RuntimePoseWindow.Bone(name, parent, point(GsonUtil.getArray(bone, "pivot")), probes));
            offsets.put(name, point(GsonUtil.getArray(bone, "offset")));
        }
        byte[] palette = new byte[128];
        JsonArray ids = GsonUtil.getArray(json, "palette_ids");
        if (ids == null || ids.size() != 128) throw new IllegalArgumentException("Invalid palette");
        for (int i = 0; i < 128; i++) {
            int id = ids.get(i).getAsInt();
            if (id < 0 || id > 255) throw new IllegalArgumentException("Invalid palette id");
            palette[i] = (byte) id;
        }
        int bandBytes = GsonUtil.getInt(json, "native_band_bytes", RuntimePoseTransport.MAP_BYTES);
        byte[] geometry = null;
        int geometryOffset = 0;
        var extraGeometries = new ArrayList<byte[]>();
        if (!GsonUtil.isNull(json, "native_static_geometry_file")) {
            Path directory = file.toAbsolutePath().getParent();
            geometry = Files.readAllBytes(directory.resolve(GsonUtil.getString(json, "native_static_geometry_file")));
            geometryOffset = GsonUtil.getInt(json, "native_static_geometry_offset", bandBytes);
            for (String extra : strings(json, "native_extra_static_geometry_files")) extraGeometries.add(Files.readAllBytes(directory.resolve(extra)));
        }
        return new RuntimePoseDefinition(modelId, GsonUtil.getDouble(json, "scale"), bones, offsets, palette,
                GsonUtil.getInt(json, "native_hierarchy_depth", 32), strings(json, "native_expressions"), floor,
                GsonUtil.getInt(json, "native_root_translation_exponent", 0), GsonUtil.getInt(json, "native_geometry_id", 0),
                bandBytes, GsonUtil.getInt(json, "native_dense_slot_bytes", NativePoseStream.DENSE_SLOT_BYTES),
                geometry, geometryOffset, extraGeometries, GsonUtil.getBoolean(json, "native_sampled_expressions", geometry != null));
    }
    private static List<String> strings(JsonObject json, String name) {
        var result = new ArrayList<String>();
        JsonArray array = GsonUtil.getArray(json, name);
        if (array != null) for (JsonElement element : array) result.add(element.getAsString());
        return result;
    }
    private static Point point(JsonArray a) {
        if (a == null || a.size() != 3) throw new IllegalArgumentException("Expected xyz");
        return new Vec(a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble());
    }

    public void validate(GenericModelImpl model) {
        if (!modelId.equals(model.getId())) throw new IllegalArgumentException("Runtime pack/model identity mismatch");
        for (var definition : bones) {
            if (!(model.getPart(definition.name()) instanceof ModelBoneImpl bone)) throw new IllegalArgumentException("Missing standard runtime bone");
            Point offset = model.getOffset(definition.name());
            if (!Objects.equals(definition.parent(), bone.getParent() == null ? null : bone.getParent().getName())
                    || definition.pivot().distance(bone.sampleLocalPose(0, BoneAnimation::weight).pivot()) > 1e-8
                    || offsets.get(definition.name()).distance(offset == null ? Vec.ZERO : offset) > 1e-8)
                throw new IllegalArgumentException("Runtime geometry mismatch: " + definition.name());
        }
    }
}
