package ca.atlasengine.multipart.animationpack;

import com.google.gson.JsonParser;
import net.minestom.server.coordinate.Vec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

import static ca.atlasengine.multipart.animationpack.CodecFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class RuntimePoseDefinitionTest {
    /** What the pack builders write for a shader-compiled model. */
    private static final String MANIFEST="""
            {"version":1,"model_id":"test_shader.bbmodel","scale":1.0,"palette_ids":%s,
             "bones":[{"name":"root","parent":null,"pivot":[0,0,0],"offset":[0,0,0],"probes":[[0,0,0],[1,0,0]]}],
             "native_progress":true,"native_appearance":true,"native_root":true,"compact_native_pose":true,"native_outline":true,
             "dense_native_history":true,"sparse_native_pose":true,"bounded_native_pose":true,"extended_native_rig":true,
             "indexed_native_pose":true,"native_hierarchy_depth":4,"packed_native_samples":true,"native_expressions":[],
             "piecewise_native_pose":true,"piecewise_header_table":true,"native_committed_floor_ticks":4,"native_playback_lag_ticks":3,
             "native_fractional_steps":true,"native_bone_glow":true,"native_root_translation_exponent":4,"native_orbit_clock":true,
             "shared_native_channels":false,"native_geometry_id":1,"native_integer_steps":true,"native_root_track":true,
             "native_band_bytes":3968,"native_dense_slot_bytes":512,"native_sampled_expressions":true}
            """.formatted(IntStream.range(4,132).boxed().toList());
    @TempDir Path directory;

    private RuntimePoseDefinition load(String json) throws IOException {
        return RuntimePoseDefinition.load(Files.writeString(directory.resolve("runtime_manifest.json"),json));
    }
    @Test void shaderModelManifestLoadsSampledExpressionsWithoutStaticGeometryFile() throws IOException {
        var definition=load(MANIFEST);
        assertNull(definition.nativeStaticGeometry());
        assertTrue(definition.nativeSampledExpressions(),"A pack without programs samples them instead");
        assertEquals(3968,definition.nativeBandBytes());assertEquals(512,definition.nativeDenseSlotBytes());
        assertEquals(4,definition.committedFloorTicks());assertEquals(3,definition.playbackLagTicks());
    }
    /** The server writes one format. A pack whose shaders miss any part of it must not load. */
    @Test void aPackWithoutAnyPartOfTheFormatHasToBeRebuilt() {
        for(String name:List.of("native_progress","native_appearance","native_root","native_root_track","native_orbit_clock","native_outline",
                "native_bone_glow","compact_native_pose","dense_native_history","sparse_native_pose","bounded_native_pose","extended_native_rig",
                "indexed_native_pose","packed_native_samples","piecewise_native_pose","piecewise_header_table","native_fractional_steps",
                "native_committed_floor_ticks")) {
            var json=JsonParser.parseString(MANIFEST).getAsJsonObject();json.remove(name);
            var failure=assertThrows(IllegalArgumentException.class,()->load(json.toString()),name);
            assertEquals("Render pack for 'test_shader.bbmodel' was built by another version of WSEE: rebuild it",failure.getMessage());
        }
    }
    @Test void layoutsTheMapCannotHoldAreRejected() {
        for(int[] bandAndSlot:new int[][]{{0,512},{4000,512},{16512,512},{3968,600},{3968,1152}})
            assertThrows(IllegalArgumentException.class,()->definition(BONE,bandAndSlot[0],bandAndSlot[1],4,1,List.of()),Arrays.toString(bandAndSlot));
        assertThrows(IllegalArgumentException.class,()->definition(BONE,16384,1152,7,1,List.of()));
        assertThrows(IllegalArgumentException.class,()->definition(BONE,16384,1152,6,16384,List.of()));
        assertThrows(IllegalArgumentException.class,()->definition(BONE,16384,1152,6,1,List.of("a","a")));
    }
    @Test void hierarchiesDeeperThanTheShaderAreRejectedAndDeepOnesNeedNoStack() {
        var chain=new ArrayList<RuntimePoseWindow.Bone>();
        for(int i=0;i<1024;i++)chain.add(new RuntimePoseWindow.Bone("b"+i,i==0?null:"b"+(i-1),Vec.ZERO,List.of(Vec.ONE)));
        assertDoesNotThrow(()->pose(chain,0,i->0).modelPoint("b1023",Vec.ONE));
        assertDoesNotThrow(()->chain(chain.subList(0,64)));
        assertThrows(IllegalArgumentException.class,()->chain(chain.subList(0,65)));
        assertThrows(IllegalArgumentException.class,()->definition(List.of(new RuntimePoseWindow.Bone("a","a",Vec.ZERO,List.of(Vec.ONE)))));
        assertThrows(IllegalArgumentException.class,()->definition(List.of(new RuntimePoseWindow.Bone("a","missing",Vec.ZERO,List.of(Vec.ONE)))));
    }
    /** For shaders that follow parents 64 levels up. */
    private static RuntimePoseDefinition chain(List<RuntimePoseWindow.Bone> bones) {
        var offsets=bones.stream().collect(Collectors.toMap(RuntimePoseWindow.Bone::name,bone->(net.minestom.server.coordinate.Point)Vec.ZERO));
        return new RuntimePoseDefinition("deep",1,bones,offsets,PALETTE,64,List.of(),4,6,1,16384,1152,null,0,List.of(),false);
    }
}
