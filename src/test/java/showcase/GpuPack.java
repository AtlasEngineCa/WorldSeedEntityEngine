package showcase;

import net.kyori.adventure.key.Key;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.pack.ResourcePackBundle;
import net.worldseed.particleemitter.effect.ParticleEffect;
import net.worldseed.particleemitter.render.GpuParticleAtlas;
import ca.atlasengine.resourcepack.PackBuilder;
import org.apache.commons.io.FileUtils;
import org.zeroturnaround.zip.ZipUtil;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Builds the demo's resource packs from the models and effects in {@code src/test/resources}. The output goes to {@code build}. */
public final class GpuPack {
    private static final Path RESOURCES = Path.of("src/test/resources"), ASSETS = Path.of("build/demo-assets"), OUT = Path.of("build/demo-gpu-pack");

    private GpuPack() {}

    /** Builds the packs and loads the models and effects into the engine. Returns the packs to send to players. */
    public static ResourcePackBundle load() throws IOException {
        FileUtils.deleteDirectory(ASSETS.toFile());
        Path sources = Files.createDirectories(ASSETS.resolve("sources")), pack = ASSETS.resolve("resourcepack");
        for (String model : Stage.MODELS) Files.copy(RESOURCES.resolve("bbmodel").resolve(model), sources.resolve(model));
        FileUtils.copyDirectory(RESOURCES.resolve("gear-city/particles").toFile(), sources.toFile());
        FileUtils.copyDirectory(RESOURCES.resolve("resourcepack_template").toFile(), pack.toFile());
        screen(pack);
        Panel.font(pack);
        toast(pack);
        // The text shader draws the effects. Their font goes into the pack, its manifest next to the effects.
        var effects = new ArrayList<ParticleEffect>();
        try (var files = Files.list(sources)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".particle.json")).sorted().toList()) effects.add(ParticleEffect.load(file));
        }
        GpuParticleAtlas atlas = GpuParticleAtlas.of(Key.key("wsee", "fx"), effects);
        atlas.writeResourcePack(pack);
        Panel.shader(pack);
        atlas.saveManifest(sources.resolve("gpu_atlas.json"));
        Files.writeString(ASSETS.resolve("model_mappings.json"), PackBuilder.generate(sources, pack, ASSETS.resolve("models")).modelMappings());

        try {
            build(PackTools.python());
        } catch (IOException | InterruptedException e) {
            IO.println("The GPU pack could not be built: " + e.getMessage() + "\nThe demo uses CPU rendering. See docs/gpu-animation.md.");
            // The effects need the GPU pack's shader. Simulated on the server they are too many packets, so there are none.
            FileUtils.deleteDirectory(ASSETS.resolve("particles").toFile());
            ModelEngine.loadPack(ASSETS);
            Path zip = ASSETS.resolve("resourcepack.zip");
            ZipUtil.pack(pack.toFile(), zip.toFile());
            return ResourcePackBundle.single(zip);
        }
        ModelEngine.loadPack(OUT);
        GpuParticles.load(OUT.resolve("assets/particles"));
        Panel.moves = true;
        return ResourcePackBundle.fromDirectory(OUT);
    }

    private static void build(String python) throws IOException, InterruptedException {
        PackTools.shaders(python);
        var command = new ArrayList<>(List.of(python, "tools/build_gpu_pack.py", "--assets", ASSETS.toString(), "--out", OUT.toString()));
        for (String model : Stage.MODELS) command.addAll(List.of("--model", model, "--max-instances", model + "=" + Stage.instances(model)));
        for (String model : Stage.CROWD_MODELS) command.addAll(List.of("--shader-model", model));
        PackTools.run(command);
    }

    /** Hides the crosshair, the hotbar, the hearts and the food, and adds the black glyph that fades the screen. */
    private static void screen(Path pack) throws IOException {
        var blank = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (String sprite : List.of("crosshair", "hotbar", "hotbar_selection", "hotbar_offhand_left", "hotbar_offhand_right",
                "heart/container", "heart/full", "heart/half", "food_empty", "food_full", "food_half", "experience_bar_background", "experience_bar_progress"))
            image(blank, pack.resolve("assets/minecraft/textures/gui/sprites/hud/" + sprite + ".png"));
        image(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), pack.resolve("assets/wsee/textures/font/black.png"));
        Path font = pack.resolve("assets/wsee/font/black.json");
        Files.createDirectories(font.getParent());
        Files.writeString(font, """
                {"providers": [{"type": "bitmap", "file": "wsee:font/black.png", "height": 1024, "ascent": 512, "chars": ["\\ue000"]}]}
                """);
    }

    /** The languages of Minecraft 26.4.1. */
    private static final String LANGUAGES = """
            af_za ar_sa ast_es az_az ba_ru bar be_by be_latn bg_bg br_fr brb bs_ba ca_es cbk_zam cs_cz cv_cu cy_gb da_dk de_at de_ch de_de el_gr en_au en_ca
            en_gb en_nz en_pt en_ud en_us enp enws eo_uy es_ar es_cl es_ec es_es es_mx es_uy es_ve esan et_ee eu_es fa_ir fi_fi fil_ph fo_fo fr_ca fr_ch fr_fr
            fra_de fur_it fy_nl ga_ie gd_gb gl_es go_fr got_de hal_ua haw_us he_il hi_in hn_no hr_hr hu_hu hy_am id_id ig_ng io_en is_is isv it_it ja_jp jbo_en
            jv_id ka_ge kk_kz kn_in ko_kr ksh kw_gb ky_kg la_la lb_lu li_li lmo lo_la lol_us lt_lt lv_lv lzh mk_mk mn_mn ms_my mt_mt nah nds_de nl_be nl_nl nn_no
            no_no oc_fr ovd pl_pl pls pt_br pt_pt qcb_es qid qya_aa ro_ro rpr ru_ru ry_ua sah_sah se_no sk_sk sl_si so_so sq_al sr_cs sr_sp sv_se sxu szl ta_in
            th_th tl_ph tlh_aa tok tr_tr tt_ru tzo_mx uk_ua uz_uz val_es vec_it vi_vn vp_vl vro yi_de yo_ng zh_cn zh_hk zh_tw zlm_arab
            """;
    /** The line above the title of an anecdote. The client looks for it in its own language first, so every one has it. */
    private static void toast(Path pack) throws IOException {
        Path folder = Files.createDirectories(pack.resolve("assets/wsee/lang"));
        for (String language : LANGUAGES.strip().split("\\s+")) Files.writeString(folder.resolve(language + ".json"), "{\"advancements.toast.task\": \"Anecdote found\"}");
    }

    static void image(BufferedImage image, Path file) throws IOException {
        Files.createDirectories(file.getParent());
        ImageIO.write(image, "png", file.toFile());
    }
}
