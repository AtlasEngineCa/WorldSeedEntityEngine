package showcase;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.util.ARGBLike;
import net.kyori.adventure.util.RGBLike;
import net.minestom.server.MinecraftServer;
import net.minestom.server.color.AlphaColor;
import net.minestom.server.color.Color;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.Instance;
import net.minestom.server.network.NetworkBuffer;
import net.minestom.server.network.packet.server.play.ChunkBiomesPacket;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.world.attribute.AmbientParticle;
import net.minestom.server.world.biome.Biome;
import net.minestom.server.world.biome.BiomeEffects;
import net.minestom.server.registry.HolderSet;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.utils.EaseFunction;
import net.minestom.server.utils.PacketSendingUtils;
import net.minestom.server.world.DimensionType;
import net.minestom.server.world.attribute.EnvironmentAttribute;
import net.minestom.server.world.clock.WorldClock;
import net.minestom.server.world.timeline.Timeline;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * The film's own sky. The dimension has one timeline, and the world's clock is not a time of day but a place in the
 * story: 0 a bright morning, 1000 the invasion, 2000 the light after it, 3000 that evening.
 */
final class Sky {
    static final int DAY = 0, INVASION = 1000, DAWN = 2000, EVENING = 3000;

    private final Instance instance;
    Sky(Instance instance) { this.instance = instance; }

    static RegistryKey<DimensionType> dimension() {
        Timeline story = Timeline.builder().clock(WorldClock.OVERWORLD).periodTicks(24000)
                .track(EnvironmentAttribute.SKY_COLOR, colors(EnvironmentAttribute.SKY_COLOR, 0x62AEF0, 0x010103, 0x5E74C4, 0x5C62B4))
                .track(EnvironmentAttribute.FOG_COLOR, colors(EnvironmentAttribute.FOG_COLOR, 0xD8ECF8, 0x070B10, 0xFFC08A, 0xFFB07A))
                .track(EnvironmentAttribute.SKY_LIGHT_COLOR, colors(EnvironmentAttribute.SKY_LIGHT_COLOR, 0xFFF8EA, 0xA9BDCF, 0xFFD9B0, 0xFFC795))
                .track(EnvironmentAttribute.SKY_LIGHT_FACTOR, floats(EnvironmentAttribute.SKY_LIGHT_FACTOR, 1f, 0.16f, 0.92f, 0.6f))
                .track(EnvironmentAttribute.STAR_BRIGHTNESS, floats(EnvironmentAttribute.STAR_BRIGHTNESS, 0f, 0.22f, 0f, 0.15f))
                .track(EnvironmentAttribute.SUN_ANGLE, floats(EnvironmentAttribute.SUN_ANGLE, 42f, 112f, 76f, 83f))
                // It stays below the horizon: whoever walks about in the battle would see it over the east side as a white block.
                .track(EnvironmentAttribute.MOON_ANGLE, floats(EnvironmentAttribute.MOON_ANGLE, 222f, 250f, 256f, 263f))
                .track(EnvironmentAttribute.CLOUD_COLOR, alphas(EnvironmentAttribute.CLOUD_COLOR, 0xE6FFFFFF, 0xE60A0B11, 0xE6FFD2B4, 0xE6FFBE96))
                .track(EnvironmentAttribute.SUNRISE_SUNSET_COLOR, alphas(EnvironmentAttribute.SUNRISE_SUNSET_COLOR, 0x00FFB070, 0x00102028, 0xE0FF9A4A, 0xE0FF8A3C))
                // In the dark the far side of the city fades away.
                .track(EnvironmentAttribute.FOG_START_DISTANCE, floats(EnvironmentAttribute.FOG_START_DISTANCE, 0f, 24f, 0f, 0f))
                .track(EnvironmentAttribute.FOG_END_DISTANCE, floats(EnvironmentAttribute.FOG_END_DISTANCE, 1024f, 300f, 1024f, 1024f))
                .build();
        prepare();
        RegistryKey<Timeline> key = MinecraftServer.getTimelineRegistry().register(Key.key("wsee", "story"), story);
        DimensionType type = DimensionType.builder().skylight(true).height(384).minY(-64).logicalHeight(384).ambientLight(0f)
                .setAttribute(EnvironmentAttribute.AMBIENT_LIGHT_COLOR, new Color(0x1A1826))
                .setAttribute(EnvironmentAttribute.CLOUD_HEIGHT, 150f)
                .defaultClock(WorldClock.OVERWORLD)
                .timelines(HolderSet.direct(key))
                .build();
        return MinecraftServer.getDimensionTypeRegistry().register(Key.key("wsee", "gear_city"), type);
    }

    /** The dead bring their own land with them: withered green, black water, and ash in the air. */
    private static final RegistryKey<Biome> UNDERWORLD = MinecraftServer.getBiomeRegistry().register(Key.key("wsee", "underworld"), Biome.builder()
            .temperature(0.5f).downfall(0f).precipitation(false)
            .setAttribute(EnvironmentAttribute.AMBIENT_PARTICLES, List.of(new AmbientParticle(Particle.WHITE_ASH, 0.018f), new AmbientParticle(Particle.ASH, 0.006f)))
            .effects(BiomeEffects.builder().waterColor(new Color(0x0E2A2C)).grassColor(new Color(0x4A4640)).foliageColor(new Color(0x413C3A)).dryFoliageColor(new Color(0x413C3A)).build())
            .build());
    /** Chunks from the middle of the street, the nearest first; how many of them are the underworld's now. */
    private List<Chunk> land;
    private int taken;
    private static final double SPREAD = 110;

    /** Has to be called before the first player joins: the client learns the biomes when it does. */
    static void prepare() { UNDERWORLD.key(); }

    /** It spreads from where the ground broke open, and leaves the same way as the dawn comes. */
    private void spread(int beat) {
        ready();
        double part = beat < Stage.FALL ? ease((beat - Street.MORE + 10) / SPREAD) : 1 - ease((beat - Stage.FALL - 60) / SPREAD);
        take(beat == 1 - Stage.INTRO ? 0 : (int) Math.round(part * land.size()));
    }

    /** The city's own land again, wherever the film was. */
    void clear() {
        ready();
        take(0);
    }

    /** The part of the land that is the underworld's now, from none to all of it: 0 to 1. */
    double dark() { return land == null ? 0 : taken / (double) land.size(); }

    private void ready() {
        if (land == null) {
            land = new ArrayList<>(instance.getChunks());
            land.removeIf(c -> Math.abs(c.getChunkX()) > 12 || Math.abs(c.getChunkZ()) > 12);   // the show has more of the empty land round the city loaded
            land.sort(Comparator.comparingDouble(c -> Math.hypot(c.getChunkX() * 16 + 8 - 75, c.getChunkZ() * 16 + 8)));
        }
    }

    /** Gives it this many chunks. */
    private void take(int want) {
        if (want == taken) return;
        boolean dark = want > taken;
        int id = MinecraftServer.getBiomeRegistry().getId(dark ? UNDERWORLD : Biome.PLAINS);
        var changed = new ArrayList<ChunkBiomesPacket.ChunkBiomeData>();
        for (Chunk chunk : land.subList(Math.min(want, taken), Math.max(want, taken))) {
            var sections = chunk.getSections();
            sections.forEach(section -> section.biomePalette().fill(id));
            chunk.invalidate();
            // A section that is one biome throughout: no bits per entry, then the biome.
            changed.add(new ChunkBiomesPacket.ChunkBiomeData(chunk.getChunkX(), chunk.getChunkZ(), NetworkBuffer.makeArray(buffer -> {
                for (int i = 0; i < sections.size(); i++) { buffer.write(NetworkBuffer.BYTE, (byte) 0); buffer.write(NetworkBuffer.VAR_INT, id); }
            })));
        }
        taken = want;
        instance.sendGroupedPacket(new ChunkBiomesPacket(changed));
    }

    /**
     * The biome's ash falls round the player, who does not follow the film's camera. This is the same ash round the camera.
     * @param watching those who see through it
     * @param from where they are: what already falls there is not sent again
     */
    static void ash(Collection<? extends Player> watching, Pos camera, Point from, int beat) {
        double dark = Math.min(ease((beat - Street.MORE - 10) / 80.0), 1 - ease((beat - Stage.FALL - 40) / 90.0));
        int count = (int) Math.round(12 * dark * Math.min(1, camera.distance(from) / 24));
        // In front of the camera, where it is seen.
        Point at = camera.add(camera.direction().mul(8)).add(0, 1.5, 0);
        if (count > 0) PacketSendingUtils.sendGroupedPacket(watching, new ParticlePacket(beat % 5 == 0 ? Particle.ASH : Particle.WHITE_ASH, false, false, at.x(), at.y(), at.z(), 6, 3.5f, 6, 0, count));
    }

    private static List<Timeline.Keyframe<Float>> frames(float... values) {
        var frames = new ArrayList<Timeline.Keyframe<Float>>();
        for (int i = 0; i < values.length; i++) frames.add(new Timeline.Keyframe<>(i * 1000, values[i]));
        return frames;
    }

    private static Timeline.Track<Float, Float> floats(EnvironmentAttribute<Float> of, float... values) {
        return new Timeline.Track<>(new EnvironmentAttribute.Modifier.Override<>(of.valueCodec()), frames(values), EaseFunction.LINEAR);
    }

    private static Timeline.Track<RGBLike, RGBLike> colors(EnvironmentAttribute<RGBLike> of, int... values) {
        var frames = new ArrayList<Timeline.Keyframe<RGBLike>>();
        for (int i = 0; i < values.length; i++) frames.add(new Timeline.Keyframe<>(i * 1000, new Color(values[i])));
        return new Timeline.Track<>(new EnvironmentAttribute.Modifier.Override<>(of.valueCodec()), frames, EaseFunction.LINEAR);
    }

    private static Timeline.Track<ARGBLike, ARGBLike> alphas(EnvironmentAttribute<ARGBLike> of, int... values) {
        var frames = new ArrayList<Timeline.Keyframe<ARGBLike>>();
        for (int i = 0; i < values.length; i++) frames.add(new Timeline.Keyframe<>(i * 1000, new AlphaColor(values[i])));
        return new Timeline.Track<>(new EnvironmentAttribute.Modifier.Override<>(of.valueCodec()), frames, EaseFunction.LINEAR);
    }

    private long shown = -1;

    /** The sky at a beat of the film: it goes dark as the ground opens, clears once the last of the dead are under, and it is evening in the celebrating city. */
    void step(int beat) {
        spread(beat);
        double dark = ease((beat - Street.MORE + 60) / 110.0), dawn = ease((beat - Stage.FALL - 40) / 170.0);
        // The sun goes down while they cheer and the camera leaves the square.
        double evening = ease((beat - Street.SQUARE + 42) / 150.0);
        long time = Math.round(1000 * (dark + dawn + evening));
        show(time);
    }

    /** Puts the story's clock at this place. */
    void show(long time) {
        if (time == shown) return;
        shown = time;
        instance.setTime(time);
    }

    private static double ease(double t) {
        t = Math.max(0, Math.min(1, t));
        return t * t * (3 - 2 * t);
    }
}
