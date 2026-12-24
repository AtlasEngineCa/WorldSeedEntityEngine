package ca.atlasengine.multipart.animationpack;

import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;
import java.util.*;

/** Per-bone outline appearance; bit24 enables an exact 24-bit RGB color. */
record NativeBoneGlow(byte[] common,Map<UUID,byte[]> viewers,boolean enabled,Map<UUID,Integer> carrierOverrides) {
    static int offset(int bones){return offset(bones,RuntimePoseTransport.MAP_BYTES);}
    static int offset(int bones,int bandBytes){return RuntimePoseTransport.appearanceOffset(bones,bandBytes)-((bones*4+127)/128)*128;}
    static NativeBoneGlow capture(GenericModelImpl model, List<RuntimePoseWindow.Bone> bones, byte[] palette) {
        int n = bones.size();
        boolean anyCommon = false;
        boolean anyOverrides = false;
        for (int i = 0; i < n; i++) {
            if (model.getPart(bones.get(i).name()) instanceof ModelBonePartDisplay part && part.getEntity() != null) {
                if (((ItemDisplayMeta) part.getEntity().getEntityMeta()).isHasGlowingEffect()) anyCommon = true;
                if (part.hasViewerGlowOverrides()) anyOverrides = true;
            }
        }
        if (!anyCommon && !anyOverrides) {
            byte[] zeros = new byte[n * 4];
            Arrays.fill(zeros, palette[0]);
            return new NativeBoneGlow(zeros, Map.of(), false, Map.of());
        }
        int[] codes = new int[n];
        if (anyCommon) {
            for (int i = 0; i < n; i++) {
                if (model.getPart(bones.get(i).name()) instanceof ModelBonePartDisplay part && part.getEntity() != null) {
                    var meta = (ItemDisplayMeta) part.getEntity().getEntityMeta();
                    if (meta.isHasGlowingEffect()) {
                        codes[i] = 0x1000000 | (meta.getGlowColorOverride() < 0 ? 0xffffff : meta.getGlowColorOverride() & 0xffffff);
                    }
                }
            }
        }
        if (!anyOverrides) {
            return new NativeBoneGlow(encode(codes, palette), Map.of(), anyCommon, Map.of());
        }
        var overrides = new LinkedHashMap<UUID, int[]>();
        for (int i = 0; i < n; i++) {
            if (model.getPart(bones.get(i).name()) instanceof ModelBonePartDisplay part && part.getEntity() != null && part.hasViewerGlowOverrides()) {
                for (var entry : part.getViewerGlowOverrides().entrySet()) {
                    var values = overrides.computeIfAbsent(entry.getKey(), ignored -> codes.clone());
                    var color = entry.getValue();
                    values[i] = color == null ? 0 : 0x1000000 | color.red() << 16 | color.green() << 8 | color.blue();
                }
            }
        }
        var encoded = new LinkedHashMap<UUID, byte[]>();
        var carriers = new LinkedHashMap<UUID, Integer>();
        overrides.forEach((id, values) -> {
            encoded.put(id, encode(values, palette));
            boolean any = false;
            for (int v : values) { if (v != 0) { any = true; break; } }
            carriers.put(id, any ? 0xffffff : null);
        });
        return new NativeBoneGlow(encode(codes, palette), Collections.unmodifiableMap(encoded), anyCommon, Collections.unmodifiableMap(carriers));
    }
    static byte[] encode(int[] codes,byte[] palette) {
        byte[] out=new byte[codes.length*4];
        for(int i=0;i<codes.length;i++)for(int d=0;d<4;d++)out[i*4+d]=palette[(codes[i]>>>(7*d))&127];
        return out;
    }
    byte[] forViewer(UUID viewer){return viewers.getOrDefault(viewer,common);}
}
