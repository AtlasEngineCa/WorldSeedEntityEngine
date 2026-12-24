package ca.atlasengine.resourcepack.multipart.generator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Player;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneVFX;
import ca.atlasengine.resourcepack.PackBuilder;
import ca.atlasengine.resourcepack.multipart.parser.ModelParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BlockbenchAssetParityTest {

    private static String solidPngDataUrl(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static JsonObject findBone(ModelGenerator.BBEntityModel model, String name) {
        JsonArray bones = model.geo().getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject().getAsJsonArray("bones");
        for (JsonElement el : bones) {
            JsonObject b = el.getAsJsonObject();
            if (name.equals(b.get("name").getAsString())) return b;
        }
        return null;
    }

    @Test
    void filtersVisibilityFalseExportFalseAndUntexturedFaces() {
        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": false},
                  "name": "filter_test",
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "uuid": "c_vis", "type": "cube", "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {
                        "north": {"uv": [0, 0, 4, 4], "texture": 0},
                        "south": {"uv": [0, 0, 4, 4], "texture": null},
                        "east": {"uv": [0, 0, 4, 4], "texture": -1},
                        "west": {"uv": [0, 0, 4, 4]},
                        "up": {"uv": [0, 0, 4, 4], "texture": false}
                      }
                    },
                    {
                      "uuid": "c_hidden", "type": "cube", "visibility": false,
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                    },
                    {
                      "uuid": "c_noexport", "type": "cube", "export": false,
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                    },
                    {
                      "uuid": "c_in_hidden_group", "type": "cube",
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                    },
                    {
                      "uuid": "c_vis_child", "type": "cube",
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                    }
                  ],
                  "groups": [
                    {"uuid": "g_root", "name": "root", "origin": [0, 0, 0]},
                    {"uuid": "g_hidden", "name": "hidden_pivot", "visibility": false, "origin": [0, 4, 0]},
                    {"uuid": "g_vis_child", "name": "visible_child", "visibility": true, "origin": [0, 8, 0]},
                    {"uuid": "g_noexport", "name": "skipped_branch", "export": false, "origin": [0, 0, 0]},
                    {"uuid": "g_noexport_child", "name": "skipped_descendant", "origin": [0, 0, 0]}
                  ],
                  "outliner": [
                    {
                      "uuid": "g_root",
                      "children": [
                        "c_vis", "c_hidden", "c_noexport",
                        {
                          "uuid": "g_hidden",
                          "children": [
                            "c_in_hidden_group",
                            {"uuid": "g_vis_child", "children": ["c_vis_child"]}
                          ]
                        },
                        {
                          "uuid": "g_noexport",
                          "children": [
                            {"uuid": "g_noexport_child", "children": ["c_vis"]}
                          ]
                        }
                      ]
                    }
                  ],
                  "textures": []
                }
                """;

        ModelGenerator.BBEntityModel model = ModelGenerator.generate(new PackBuilder.Model(bbmodel, "filter_test", null));

        JsonObject root = findBone(model, "root");
        assertNotNull(root);
        assertEquals(1, root.getAsJsonArray("cubes").size(), "only c_vis must remain on root");
        JsonObject uv = root.getAsJsonArray("cubes").get(0).getAsJsonObject().getAsJsonObject("uv");
        assertTrue(uv.has("north"), "textured face must be kept");
        assertFalse(uv.has("south"), "texture: null face must be skipped");
        assertFalse(uv.has("east"), "texture: -1 face must be skipped");
        assertFalse(uv.has("west"), "missing texture face must be skipped");
        assertFalse(uv.has("up"), "texture: false face must be skipped");

        // visibility: false group preserves empty pivot bone, skips its direct geometry, keeps explicit visible descendant
        JsonObject hiddenPivot = findBone(model, "hidden_pivot");
        assertNotNull(hiddenPivot, "visibility: false group must remain as pivot bone");
        assertEquals(0, hiddenPivot.getAsJsonArray("cubes").size(), "visibility: false group must not emit direct cubes");

        JsonObject visChild = findBone(model, "visible_child");
        assertNotNull(visChild);
        assertEquals("hidden_pivot", visChild.get("parent").getAsString());
        assertEquals(1, visChild.getAsJsonArray("cubes").size());

        // export: false group skips entire subtree
        assertNull(findBone(model, "skipped_branch"));
        assertNull(findBone(model, "skipped_descendant"));
    }

    @Test
    void boxUvAndMirrorUvGenerateExactBedrockRectangles(@TempDir Path tempDir) throws Exception {
        String texUrl = solidPngDataUrl(64, 64, Color.BLUE);
        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": true},
                  "name": "box_uv_test",
                  "resolution": {"width": 64, "height": 64},
                  "elements": [
                    {
                      "uuid": "c_normal", "type": "cube",
                      "from": [0, 0, 0], "to": [8, 12, 4], "origin": [0, 0, 0],
                      "uv_offset": [10, 20], "mirror_uv": false
                    },
                    {
                      "uuid": "c_mirrored", "type": "cube",
                      "from": [0, 0, 0], "to": [8, 12, 4], "origin": [0, 0, 0],
                      "uv_offset": [10, 20], "mirror_uv": true
                    }
                  ],
                  "outliner": [
                    {"uuid": "b1", "name": "normal_bone", "origin": [0, 0, 0], "children": ["c_normal"]},
                    {"uuid": "b2", "name": "mirror_bone", "origin": [0, 0, 0], "children": ["c_mirrored"]}
                  ],
                  "textures": [{"id": "0", "name": "skin.png", "source": "%s"}]
                }
                """.formatted(texUrl);

        ModelGenerator.BBEntityModel generated = ModelGenerator.generate(new PackBuilder.Model(bbmodel, "box_uv_test", null));

        // w=8, h=12, d=4, u=10, v=20:
        // north: [u+d, v+d, u+d+w, v+d+h] = [14, 24, 22, 36] -> uv=[14, 24], uv_size=[8, 12]
        // east:  [u, v+d, u+d, v+d+h]     = [10, 24, 14, 36] -> uv=[10, 24], uv_size=[4, 12]
        // west:  [u+d+w, v+d, u+d+w+d, v+d+h] = [22, 24, 26, 36] -> uv=[22, 24], uv_size=[4, 12]
        // south: [u+d+w+d, v+d, u+d+w+d+w, v+d+h] = [26, 24, 34, 36] -> uv=[26, 24], uv_size=[8, 12]
        JsonObject normalUv = findBone(generated, "normal_bone").getAsJsonArray("cubes").get(0).getAsJsonObject().getAsJsonObject("uv");
        assertEquals(6, normalUv.size());
        assertArrayEquals(new double[]{14, 24}, arr2(normalUv.getAsJsonObject("north").getAsJsonArray("uv")), 1e-6);
        assertArrayEquals(new double[]{8, 12}, arr2(normalUv.getAsJsonObject("north").getAsJsonArray("uv_size")), 1e-6);
        assertArrayEquals(new double[]{10, 24}, arr2(normalUv.getAsJsonObject("east").getAsJsonArray("uv")), 1e-6);
        assertArrayEquals(new double[]{4, 12}, arr2(normalUv.getAsJsonObject("east").getAsJsonArray("uv_size")), 1e-6);
        assertArrayEquals(new double[]{22, 24}, arr2(normalUv.getAsJsonObject("west").getAsJsonArray("uv")), 1e-6);
        assertArrayEquals(new double[]{26, 24}, arr2(normalUv.getAsJsonObject("south").getAsJsonArray("uv")), 1e-6);

        // mirror_uv: true -> U is mirrored on every face AND east/west are swapped
        // mirrored north: [22, 24, 14, 36] -> uv=[22, 24], uv_size=[-8, 12]
        // mirrored east (from west): [26, 24, 22, 36] -> uv=[26, 24], uv_size=[-4, 12]
        // mirrored west (from east): [14, 24, 10, 36] -> uv=[14, 24], uv_size=[-4, 12]
        JsonObject mirrorUv = findBone(generated, "mirror_bone").getAsJsonArray("cubes").get(0).getAsJsonObject().getAsJsonObject("uv");
        assertArrayEquals(new double[]{22, 24}, arr2(mirrorUv.getAsJsonObject("north").getAsJsonArray("uv")), 1e-6);
        assertArrayEquals(new double[]{-8, 12}, arr2(mirrorUv.getAsJsonObject("north").getAsJsonArray("uv_size")), 1e-6);
        assertArrayEquals(new double[]{26, 24}, arr2(mirrorUv.getAsJsonObject("east").getAsJsonArray("uv")), 1e-6);
        assertArrayEquals(new double[]{-4, 12}, arr2(mirrorUv.getAsJsonObject("east").getAsJsonArray("uv_size")), 1e-6);
        assertArrayEquals(new double[]{14, 24}, arr2(mirrorUv.getAsJsonObject("west").getAsJsonArray("uv")), 1e-6);
        assertArrayEquals(new double[]{-4, 12}, arr2(mirrorUv.getAsJsonObject("west").getAsJsonArray("uv_size")), 1e-6);

        // Verify full ModelParser item JSON round-trip (scaled by 16/64 = 0.25)
        ModelParser.ModelEngineFiles parsed = ModelParser.parse(List.of(generated), tempDir);
        ModelParser.ModelFile normalState = parsed.models().stream().filter(m -> m.state() == ModelParser.TextureState.NORMAL).findFirst().orElseThrow();
        JsonObject northItemFace = normalState.bones().get("normal_bone.json")
                .getAsJsonArray("elements").get(0).getAsJsonObject()
                .getAsJsonObject("faces").getAsJsonObject("north");
        assertArrayEquals(new double[]{3.5, 6.0, 5.5, 9.0}, arr4(northItemFace.getAsJsonArray("uv")), 1e-6);
    }

    @Test
    void emissiveAndUnshadedElementsEmitValidMinecraft264Json(@TempDir Path tempDir) throws Exception {
        String texUrl = solidPngDataUrl(16, 16, Color.WHITE);
        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": false},
                  "name": "emissive_test",
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "uuid": "c_noshade", "type": "cube", "shade": false, "light_emission": 12,
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                    },
                    {
                      "uuid": "c_emissive_tex", "type": "cube",
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 1}}
                    },
                    {
                      "uuid": "c_emissive_mode", "type": "cube", "render_mode": "emissive",
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                    },
                    {
                      "uuid": "c_plain", "type": "cube",
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                    }
                  ],
                  "outliner": [
                    {"uuid": "b1", "name": "b_noshade", "origin": [0, 0, 0], "children": ["c_noshade"]},
                    {"uuid": "b2", "name": "b_emissive_tex", "origin": [0, 0, 0], "children": ["c_emissive_tex"]},
                    {"uuid": "b3", "name": "b_emissive_mode", "origin": [0, 0, 0], "children": ["c_emissive_mode"]},
                    {"uuid": "b4", "name": "b_plain", "origin": [0, 0, 0], "children": ["c_plain"]}
                  ],
                  "textures": [
                    {"id": "0", "name": "base.png", "source": "%s"},
                    {"id": "1", "name": "eyes_e.png", "source": "%s"}
                  ]
                }
                """.formatted(texUrl, texUrl);

        ModelGenerator.BBEntityModel generated = ModelGenerator.generate(new PackBuilder.Model(bbmodel, "emissive_test", null));
        ModelParser.ModelEngineFiles parsed = ModelParser.parse(List.of(generated), tempDir);
        ModelParser.ModelFile normal = parsed.models().stream().filter(m -> m.state() == ModelParser.TextureState.NORMAL).findFirst().orElseThrow();

        JsonObject elNoShade = normal.bones().get("b_noshade.json").getAsJsonArray("elements").get(0).getAsJsonObject();
        assertFalse(elNoShade.get("shade").getAsBoolean());
        assertEquals(12, elNoShade.get("light_emission").getAsInt());

        JsonObject elEmissiveTex = normal.bones().get("b_emissive_tex.json").getAsJsonArray("elements").get(0).getAsJsonObject();
        assertFalse(elEmissiveTex.has("shade"), "default shade: true should stay omitted");
        assertEquals(15, elEmissiveTex.get("light_emission").getAsInt());

        JsonObject elEmissiveMode = normal.bones().get("b_emissive_mode.json").getAsJsonArray("elements").get(0).getAsJsonObject();
        assertEquals(15, elEmissiveMode.get("light_emission").getAsInt());

        JsonObject elPlain = normal.bones().get("b_plain.json").getAsJsonArray("elements").get(0).getAsJsonObject();
        assertFalse(elPlain.has("shade"));
        assertFalse(elPlain.has("light_emission"));
    }

    @Test
    void multiLayerTextureCompositingAndFrameOrderMcmeta() throws Exception {
        String redUrl = solidPngDataUrl(4, 4, new Color(255, 0, 0, 255));
        String blueUrl = solidPngDataUrl(4, 4, new Color(0, 0, 255, 255));
        String greenUrl = solidPngDataUrl(4, 4, new Color(0, 255, 0, 255));
        String stripUrl = solidPngDataUrl(4, 16, new Color(255, 255, 255, 255)); // 4 frames of 4x4

        String texturesJson = """
                [
                  {
                    "id": "0", "name": "layered.png", "width": 4, "height": 4, "layers_enabled": true,
                    "layers": [
                      {"name": "base", "visible": true, "opacity": 100, "data_url": "%s"},
                      {"name": "hidden", "visible": false, "opacity": 100, "data_url": "%s"},
                      {"name": "overlay", "visible": true, "opacity": 50, "data_url": "%s"}
                    ]
                  },
                  {
                    "id": "1", "name": "anim_back.png", "width": 4, "height": 16, "uv_width": 4, "uv_height": 4,
                    "frame_time": 2, "frame_interpolate": true, "frame_order_type": "backwards",
                    "source": "%s"
                  },
                  {
                    "id": "2", "name": "anim_custom.png", "width": 4, "height": 16, "uv_width": 4, "uv_height": 4,
                    "frame_time": 3, "frame_order_type": "custom", "frame_order": "0 2 3 1",
                    "source": "%s"
                  },
                  {
                    "id": "3", "name": "anim_loop.png", "width": 4, "height": 16, "uv_width": 4, "uv_height": 4,
                    "frame_time": 4, "frame_order_type": "loop",
                    "source": "%s"
                  }
                ]
                """.formatted(redUrl, greenUrl, blueUrl, stripUrl, stripUrl, stripUrl);

        var textures = TextureGenerator.generate(JsonParser.parseString(texturesJson).getAsJsonArray(), null, 16, 16);

        // Verify SrcOver alpha-composited pixel: 50% blue over 100% red -> ~(128, 0, 128, 255), green skipped!
        BufferedImage comp = ImageIO.read(new ByteArrayInputStream(textures.get("0").value()));
        assertNotNull(comp);
        int argb = comp.getRGB(0, 0);
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        assertEquals(255, a);
        assertTrue(Math.abs(r - 128) <= 2, "red channel expected ~128, got " + r);
        assertEquals(0, g, "hidden green layer must be skipped");
        assertTrue(Math.abs(b - 128) <= 2, "blue channel expected ~128, got " + b);

        // Backwards frame order: [3, 2, 1, 0]
        JsonObject backAnim = textures.get("1").mcmeta().getAsJsonObject("animation");
        assertEquals(2, backAnim.get("frametime").getAsInt());
        assertTrue(backAnim.get("interpolate").getAsBoolean());
        assertArrayEquals(new int[]{3, 2, 1, 0}, intArr(backAnim.getAsJsonArray("frames")));

        // Custom frame order: [0, 2, 3, 1]
        JsonObject customAnim = textures.get("2").mcmeta().getAsJsonObject("animation");
        assertEquals(3, customAnim.get("frametime").getAsInt());
        assertArrayEquals(new int[]{0, 2, 3, 1}, intArr(customAnim.getAsJsonArray("frames")));

        // Standard loop omits explicit frames array
        JsonObject loopAnim = textures.get("3").mcmeta().getAsJsonObject("animation");
        assertEquals(4, loopAnim.get("frametime").getAsInt());
        assertFalse(loopAnim.has("frames"));
    }

    @Test
    void linkedRelativeExternalTexturesResolveFromBbmodelDirectory(@TempDir Path tempDir) throws Exception {
        Path modelDir = tempDir.resolve("bbmodels/creatures");
        Path texDir = modelDir.resolve("textures");
        Files.createDirectories(texDir);

        BufferedImage green = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = green.createGraphics();
        g.setColor(new Color(12, 234, 56, 255));
        g.fillRect(0, 0, 4, 4);
        g.dispose();
        ImageIO.write(green, "png", texDir.resolve("linked_skin.png").toFile());

        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": false},
                  "name": "linked_mob",
                  "resolution": {"width": 16, "height": 16},
                  "elements": [{
                    "uuid": "c1", "type": "cube", "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                    "faces": {"north": {"uv": [0, 0, 4, 4], "texture": 0}}
                  }],
                  "outliner": [{"uuid": "b1", "name": "body", "origin": [0, 0, 0], "children": ["c1"]}],
                  "textures": [
                    {"id": "0", "name": "linked_skin.png", "relative_path": "textures/linked_skin.png", "source": ""}
                  ]
                }
                """;
        Files.writeString(modelDir.resolve("linked_mob.bbmodel"), bbmodel, StandardCharsets.UTF_8);

        Path rpDir = tempDir.resolve("out/rp");
        Path dataDir = tempDir.resolve("out/models");
        PackBuilder.generate(tempDir.resolve("bbmodels"), rpDir, dataDir);

        Path writtenTex = rpDir.resolve("assets/worldseed/textures/item/creatures/linked_mob.bbmodel/normal/0.png");
        assertTrue(Files.isRegularFile(writtenTex), "external texture must be written into resourcepack");
        BufferedImage loaded = ImageIO.read(writtenTex.toFile());
        assertEquals(4, loaded.getWidth());
        assertEquals(new Color(12, 234, 56, 255).getRGB(), loaded.getRGB(0, 0));
    }

    @Test
    void ikBakingTwoBoneAndFabrikReachesTargetAtRuntime() {
        // Build a 2-bone leg (thigh -> shin -> foot) and a 3-bone tail (t1 -> t2 -> t3 -> tip) driven by IK null objects.
        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": false},
                  "name": "ik_rig",
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "uuid": "null_foot", "type": "null_object", "name": "foot_ik",
                      "position": [0, 0, 0], "ik_source": "u_thigh", "ik_target": "u_foot"
                    },
                    {
                      "uuid": "null_tail", "type": "null_object", "name": "tail_ik",
                      "position": [0, 0, 12], "ik_source": "u_t1", "ik_target": "u_tip"
                    }
                  ],
                  "groups": [
                    {"uuid": "u_thigh", "name": "thigh", "origin": [0, 12, 0], "rotation": [0, 0, 0]},
                    {"uuid": "u_shin", "name": "shin", "origin": [0, 6, 0], "rotation": [0, 0, 0]},
                    {"uuid": "u_foot", "name": "foot", "origin": [0, 0, 0], "rotation": [0, 0, 0]},
                    {"uuid": "u_t1", "name": "t1", "origin": [0, 0, 0], "rotation": [0, 0, 0]},
                    {"uuid": "u_t2", "name": "t2", "origin": [0, 0, 4], "rotation": [0, 0, 0]},
                    {"uuid": "u_t3", "name": "t3", "origin": [0, 0, 8], "rotation": [0, 0, 0]},
                    {"uuid": "u_tip", "name": "tip", "origin": [0, 0, 12], "rotation": [0, 0, 0]}
                  ],
                  "outliner": [
                    {"uuid": "u_thigh", "children": [
                      {"uuid": "u_shin", "children": [
                        {"uuid": "u_foot", "children": []}
                      ]}
                    ]},
                    {"uuid": "u_t1", "children": [
                      {"uuid": "u_t2", "children": [
                        {"uuid": "u_t3", "children": [
                          {"uuid": "u_tip", "children": []}
                        ]}
                      ]}
                    ]}
                  ],
                  "textures": [],
                  "animations": [
                    {
                      "uuid": "anim1", "name": "step", "length": 0.5, "loop": "once",
                      "animators": {
                        "null_foot": {
                          "name": "foot_ik", "type": "null_object",
                          "keyframes": [
                            {"channel": "position", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                            {"channel": "position", "time": 0.5, "interpolation": "linear", "data_points": [{"x": 0, "y": 4, "z": 6}]}
                          ]
                        },
                        "null_tail": {
                          "name": "tail_ik", "type": "null_object",
                          "keyframes": [
                            {"channel": "position", "time": 0.0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                            {"channel": "position", "time": 0.5, "interpolation": "linear", "data_points": [{"x": 4, "y": 4, "z": -6}]}
                          ]
                        }
                      }
                    }
                  ]
                }
                """;

        ModelGenerator.BBEntityModel generated = ModelGenerator.generate(new PackBuilder.Model(bbmodel, "ik_rig", null));
        JsonObject animStep = generated.animations().getAsJsonObject("animations").getAsJsonObject("step");
        JsonObject bones = animStep.getAsJsonObject("bones");

        assertTrue(bones.has("thigh"), "2-bone IK must bake rotation keyframes onto thigh");
        assertTrue(bones.has("shin"), "2-bone IK must bake rotation keyframes onto shin");
        assertTrue(bones.has("t1") && bones.has("t2") && bones.has("t3"), "3-bone FABRIK must bake rotation keyframes onto t1, t2, t3");

        // Now evaluate the baked keyframes through the real WSEE runtime bone hierarchy!
        net.minestom.server.MinecraftServer.init();
        IkTestModel runtimeModel = new IkTestModel(generated.geo());
        AnimationHandlerImpl handler = new AnimationHandlerImpl(runtimeModel) {
            @Override protected void loadDefaultAnimations() {}
        };
        try {
            handler.registerAnimation("step", animStep, 0);
            handler.playRepeat("step");
            handler.getAnimation("step").seek(0.5); // final frame: foot target = (0, 4, 6), tail target = (4, 4, 6) in BB units

            // Convert BB units -> engine quarter-scale units (model at origin, scale 1, display div 4 = BB/16)
            // Foot bone pivot in engine space is (0, 0, 0); transformed by thigh->shin->foot gives (0, 4, 6) * 0.25 = (0, 1, 1.5)
            ModelBoneImpl.beginDrawFrame();
            Point footEngine = runtimeModel.getPart("foot").applyTransform(Vec.ZERO);
            assertEquals(0.0, footEngine.x(), 0.05, "2-bone IK foot X");
            assertEquals(4.0 * 0.25, footEngine.y(), 0.05, "2-bone IK foot Y");
            assertEquals(6.0 * 0.25, footEngine.z(), 0.05, "2-bone IK foot Z");

            Point tipEngine = runtimeModel.getPart("tip").applyTransform(new Vec(0, 0, 12 * 0.25));
            assertEquals(4.0 * 0.25, tipEngine.x(), 0.08, "3-bone FABRIK tip X");
            assertEquals(4.0 * 0.25, tipEngine.y(), 0.08, "3-bone FABRIK tip Y");
            assertEquals(6.0 * 0.25, tipEngine.z(), 0.08, "3-bone FABRIK tip Z");
        } finally {
            handler.destroy();
            runtimeModel.destroy();
            net.minestom.server.MinecraftServer.stopCleanly();
        }
    }

    @Test
    void cameraElementsAndTimelineMarkersExportCleanly() {
        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": false},
                  "name": "cutscene_test",
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "uuid": "cam1", "type": "camera", "name": "intro_cam",
                      "position": [8, 16, -12], "rotation": [15, -30, 0]
                    }
                  ],
                  "outliner": [
                    {"uuid": "rig", "name": "rig", "origin": [0, 0, 0], "children": ["cam1"]}
                  ],
                  "textures": [],
                  "animations": [
                    {
                      "uuid": "a1", "name": "intro", "length": 2.0, "loop": "once",
                      "markers": [
                        {"time": 1.25, "color": 2, "name": "hit_end"},
                        {"time": 0.4, "color": "#ff0000", "name": "hit_start"}
                      ],
                      "animators": {
                        "cam1": {
                          "name": "intro_cam", "type": "camera",
                          "keyframes": [
                            {"channel": "position", "time": 0, "interpolation": "linear", "data_points": [{"x": 0, "y": 0, "z": 0}]},
                            {"channel": "position", "time": 1, "interpolation": "linear", "data_points": [{"x": 0, "y": 8, "z": 0}]}
                          ]
                        }
                      }
                    }
                  ]
                }
                """;

        ModelGenerator.BBEntityModel generated = ModelGenerator.generate(new PackBuilder.Model(bbmodel, "cutscene_test", null));
        JsonObject camBone = findBone(generated, "intro_cam");
        assertNotNull(camBone, "camera element must export as a locator bone");
        assertTrue(camBone.get("locator").getAsBoolean());
        assertTrue(camBone.get("camera").getAsBoolean());
        assertEquals("rig", camBone.get("parent").getAsString());

        JsonObject introAnim = generated.animations().getAsJsonObject("animations").getAsJsonObject("intro");
        assertTrue(introAnim.getAsJsonObject("bones").has("intro_cam"), "camera animator keyframes must be exported");
        JsonArray markers = introAnim.getAsJsonArray("markers");
        assertEquals(2, markers.size());
        assertEquals("hit_start", markers.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals(0.4, markers.get(0).getAsJsonObject().get("time").getAsDouble(), 1e-9);
        assertEquals("hit_end", markers.get(1).getAsJsonObject().get("name").getAsString());
    }

    @Test
    void duplicateAndNonSequentialTextureIdsResolveByArrayIndexAndUntexturedCubesAreSkipped(@TempDir Path tempDir) throws Exception {
        String bodyUrl = solidPngDataUrl(4, 4, new Color(10, 200, 30, 255));
        String shinyUrl = solidPngDataUrl(4, 4, new Color(250, 200, 20, 255));
        String alphaUrl = solidPngDataUrl(4, 4, new Color(255, 0, 0, 0));

        // Matches Cobblemon/Blockbench models where texture[2] ("alpha") reuses id="0" and texture[0] has id="1".
        String bbmodel = """
                {
                  "meta": {"format_version": "5.0", "model_format": "bedrock", "box_uv": false},
                  "resolution": {"width": 16, "height": 16},
                  "elements": [
                    {
                      "uuid": "c_body", "name": "body_cube", "type": "cube",
                      "from": [0, 0, 0], "to": [4, 4, 4], "origin": [0, 0, 0],
                      "faces": {
                        "north": {"uv": [0, 0, 4, 4], "texture": 0},
                        "south": {"uv": [0, 0, 4, 4], "texture": 1}
                      }
                    },
                    {
                      "uuid": "c_hitbox", "name": "hitbox_cube", "type": "cube",
                      "from": [0, 0, 0], "to": [8, 8, 8], "origin": [0, 0, 0],
                      "faces": {
                        "north": {"uv": [0, 0, 8, 8], "texture": null},
                        "south": {"uv": [0, 0, 8, 8], "texture": false}
                      }
                    }
                  ],
                  "outliner": [
                    {"uuid": "g_body", "name": "body", "origin": [0, 0, 0], "children": ["c_body"]},
                    {"uuid": "g_hitbox", "name": "hitbox", "origin": [0, 0, 0], "children": ["c_hitbox"]}
                  ],
                  "textures": [
                    {"id": "1", "name": "mon.png", "width": 4, "height": 4, "source": "%s"},
                    {"id": "2", "name": "mon_shiny.png", "width": 4, "height": 4, "source": "%s"},
                    {"id": "1", "name": "mon_alpha.png", "width": 4, "height": 4, "source": "%s"}
                  ]
                }
                """.formatted(bodyUrl, shinyUrl, alphaUrl);

        Path bbDir = tempDir.resolve("bb");
        Path rpDir = tempDir.resolve("rp");
        Path dataDir = tempDir.resolve("data");
        Files.createDirectories(bbDir);
        Files.writeString(bbDir.resolve("mon.bbmodel"), bbmodel);

        PackBuilder.generate(bbDir, rpDir, dataDir);

        // textures[0] (mon.png, opaque green) must NOT be overwritten by textures[2] (mon_alpha.png, transparent).
        Path tex0 = rpDir.resolve("assets/worldseed/textures/item/mon.bbmodel/normal/0.png");
        assertTrue(Files.exists(tex0), "texture 0 must be written");
        BufferedImage img0 = ImageIO.read(tex0.toFile());
        int argb0 = img0.getRGB(0, 0);
        assertEquals(255, (argb0 >>> 24) & 0xFF, "texture 0 must remain opaque body texture, not alpha overlay");
        assertEquals(200, (argb0 >>> 8) & 0xFF);

        // body.json must exist and reference textures "0" and "1".
        Path bodyJson = rpDir.resolve("assets/worldseed/models/mobs/mon.bbmodel/normal/body.json");
        assertTrue(Files.exists(bodyJson));
        JsonObject bodyModel = JsonParser.parseString(Files.readString(bodyJson)).getAsJsonObject();
        JsonObject faces = bodyModel.getAsJsonArray("elements").get(0).getAsJsonObject().getAsJsonObject("faces");
        assertEquals("0", faces.getAsJsonObject("north").get("texture").getAsString());
        assertEquals("1", faces.getAsJsonObject("south").get("texture").getAsString());

        // Untextured hitbox cube must NOT produce a broken item JSON with empty faces: {}.
        Path hitboxJson = rpDir.resolve("assets/worldseed/models/mobs/mon.bbmodel/normal/hitbox.json");
        assertFalse(Files.exists(hitboxJson), "untextured hitbox bone must not emit invalid empty-faces model JSON");

        // Geo JSON still preserves the hitbox bone for server-side hitbox generation.
        JsonObject geo = JsonParser.parseString(Files.readString(dataDir.resolve("mon.bbmodel/model.geo.json"))).getAsJsonObject();
        boolean hasHitboxBone = false;
        for (JsonElement el : geo.getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject().getAsJsonArray("bones")) {
            if ("hitbox".equals(el.getAsJsonObject().get("name").getAsString())) hasHitboxBone = true;
        }
        assertTrue(hasHitboxBone, "model.geo.json must preserve hitbox bone geometry");
    }

    private static double[] arr2(JsonArray a) {
        return new double[]{a.get(0).getAsDouble(), a.get(1).getAsDouble()};
    }

    private static double[] arr4(JsonArray a) {
        return new double[]{a.get(0).getAsDouble(), a.get(1).getAsDouble(), a.get(2).getAsDouble(), a.get(3).getAsDouble()};
    }

    private static int[] intArr(JsonArray a) {
        int[] r = new int[a.size()];
        for (int i = 0; i < a.size(); i++) r[i] = a.get(i).getAsInt();
        return r;
    }

    /** Minimal runtime model that loads a generated geo JsonObject into ModelBoneVFX parts for IK verification. */
    private static final class IkTestModel extends GenericModelImpl {
        IkTestModel(JsonObject geo) {
            setPosition(Pos.ZERO);
            loadBones(geo, 1.0f);
        }

        @Override public String getId() { return "ik-test"; }
        @Override protected void registerBoneSuppliers() {
            boneSuppliers.put(_ -> true, info -> new ModelBoneVFX(info.pivot(), info.name(), info.rotation(), info.model(), info.scale()));
        }
        @Override public Point getDiff(String boneName) { return null; }
        @Override public Point getOffset(String boneName) { return null; }
    }
}
