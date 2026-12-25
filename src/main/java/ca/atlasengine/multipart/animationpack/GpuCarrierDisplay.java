package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Metadata;
import net.minestom.server.entity.MetadataDef;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.network.packet.server.SendablePacket;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import net.minestom.server.network.packet.server.play.EntityPositionSyncPacket;
import net.minestom.server.network.packet.server.play.data.PositionPath;

import java.util.*;
import java.util.function.Consumer;

/**
 * The one item display that carries a GPU model. Its item selects the map channel, its translation
 * is the playback clock ({@link NativeOrbitClock}), and the shader does everything else. It moves
 * only when the model leaves its reach.
 */
final class GpuCarrierDisplay {
    private static final class Carrier extends Entity {
        private boolean silent;
        private Consumer<Player> beforeSending=player->{};
        private final Set<Player> frozen=new HashSet<>();
        Carrier(){super(EntityType.ITEM_DISPLAY);}
        @Override public void tick(long time) { /* The stream drives this display. */ }
        @Override public Set<? extends Player> getViewers() {
            if(silent)return Set.of();
            var viewers=super.getViewers();
            return frozen.isEmpty()?viewers:viewers.stream().filter(p->!frozen.contains(p)).collect(java.util.stream.Collectors.toSet());
        }
        @Override public void sendPacketToViewers(SendablePacket packet){getViewers().forEach(beforeSending);super.sendPacketToViewers(packet);}
        @Override public void sendPacketToViewersAndSelf(SendablePacket packet){getViewers().forEach(beforeSending);super.sendPacketToViewersAndSelf(packet);}
        /**
         * refreshPosition(send=false) leaves the last synchronized position stale and can skip a
         * return to that coordinate. Advance the complete position state with no audience.
         */
        void moveSilently(Pos position) {
            silent=true;
            try {refreshPosition(position,true);}finally {silent=false;}
        }
    }

    private final Carrier entity=new Carrier();
    private final ItemDisplayMeta meta=(ItemDisplayMeta)entity.getEntityMeta();
    private RuntimePoseTransport.Binding binding;
    private String detail="";
    private boolean hidden;
    private boolean glowing;
    private int glowColor=-1;
    private Map<UUID,Integer> glowOverrides=Map.of();
    private final Set<UUID> dirtyGlow=new HashSet<>();
    private int batchDepth;

    GpuCarrierDisplay(Instance instance,Point position) {
        entity.setAutoViewable(false);
        entity.setNoGravity(true);
        entity.setSynchronizationTicks(Integer.MAX_VALUE);
        batch(()->{
            meta.setDisplayContext(ItemDisplayMeta.DisplayContext.FIXED);
            meta.setTransformationInterpolationDuration(0);
            meta.setPosRotInterpolationDuration(0);
            meta.setBrightness(15,15);
            meta.setViewRange(1000);
            // No culling box until the stream knows how far the model reaches.
            meta.setWidth(0);meta.setHeight(0);
        });
        entity.setInstance(Objects.requireNonNull(instance),new Pos(position.x(),position.y(),position.z())).join();
    }

    Entity entity(){return entity;}
    /** Runs before every packet to a viewer. */
    void beforeSending(Consumer<Player> action){entity.beforeSending=action;}

    /** Sends every change made by {@code changes} as one metadata update. */
    void update(Runnable changes){batch(changes);}
    private void batch(Runnable changes) {
        if(batchDepth++==0)meta.setNotifyAboutChanges(false);
        try {changes.run();}
        finally {if(--batchDepth==0){meta.setNotifyAboutChanges(true);flushGlow();}}
    }

    // ---- Item ----
    void setItem(RuntimePoseTransport.Binding binding){this.binding=binding;writeItem();}
    /** Swaps the carrier for one with fewer cubes ("" is all of them) without touching its clock. */
    void setDetail(String suffix) {
        if(detail.equals(suffix))return;
        detail=suffix;writeItem();
    }
    /** The outline pass of a glowing model needs the cube-packed carrier. */
    private boolean glowItem(){return binding.glowCarrier() && glowVisible();}
    private boolean glowVisible(){return glowing || glowOverrides.values().stream().anyMatch(Objects::nonNull);}
    /** Draws nothing until shown again; the entity and its clock stay. */
    void setHidden(boolean hide) {
        if(hidden==hide)return;
        hidden=hide;writeItem();
    }
    private void writeItem() {
        itemChanged=true;
        if(hidden){meta.setItemStack(ItemStack.AIR);return;}
        var item=ItemStack.of(Material.COPPER_BLOCK);
        if(binding.itemSlot()<0) {
            meta.setItemStack(item.withItemModel(binding.itemModel()+(glowItem()?"_g":detail)));
            return;
        }
        float variant=glowItem()?8f:detail.startsWith("_l")?Float.parseFloat(detail.substring(2)):0f;
        meta.setItemStack(item.withItemModel(binding.itemModel())
                .withCustomModelData(List.of((float)binding.itemSlot(),variant),List.of(),List.of(),List.of()));
    }

    // ---- Clock and place ----
    /**
     * Ticks one clock target takes to reach, and ticks between targets. A client starts towards a
     * new target from the last frame it drew, not from where the clock was by then, so every
     * target costs it part of a tick. One target per tick made clients at 30 fps stutter and fall
     * behind. The clock stops when a target is more than {@code GLIDE-GLIDE_EVERY} ticks late, which
     * is what a lost packet does to a connection. Longer glides cover more, but the clock takes
     * longer to catch up when a model comes back into view, and runs further ahead of a server that stalls.
     */
    static final int GLIDE=8, GLIDE_EVERY=5;
    /**
     * Culling is off for the last ticks of one glide in every few. A client that culls the display
     * does not move the clock's progress on: each new target starts from the progress of the last
     * frame drawn. When that was early in a glide, the clock of a model out of view falls far
     * behind, and the model stands still for up to a second when it comes back into view.
     * One frame drawn late in a glide keeps the clock close behind for as long as it is out of view.
     */
    static final int UNCULL_GLIDES=4, UNCULL_TICKS=2;
    /** Counts glides; starts anywhere, so a crowd that spawned together takes turns. */
    private int glides=entity.getEntityId()&0xffff;
    /** Sequence the running glide was sent at, or -1 while the clock rests at its target. */
    private int glideFrom=-1;
    private int clockTarget;
    private boolean itemChanged;
    /** Glides the speed of the server is taken from, an odd number. */
    private static final int PACE_GLIDES=3;
    private static final double SLOWEST=.2;
    private static final long TICK_NANOS=50_000_000;
    /** The time; tests set their own. */
    private java.util.function.LongSupplier nanos=System::nanoTime;
    /** Ticks a second during the last glides, as a share of 20, and when the running one was sent. */
    private final double[] paces=new double[PACE_GLIDES];
    private int measured;
    private long sentAt;
    /**
     * Client ticks that a glide starting now takes. They last 50 ms whatever the server does, so with
     * {@link #GLIDE} of them a model would stop between two glides of a server that runs at 12 ticks a second.
     * It takes most of the last glides to say so: one stall says nothing about the ticks after it.
     */
    private int glideTicks(int sequence,long now) {
        if(glideFrom<0){measured=0;return GLIDE;}
        paces[measured++%PACE_GLIDES]=(sequence-glideFrom)*(double)TICK_NANOS/Math.max(1,now-sentAt);
        if(measured<PACE_GLIDES)return GLIDE;
        var sorted=paces.clone();Arrays.sort(sorted);double pace=sorted[PACE_GLIDES/2];
        return pace>.95?GLIDE:(int)Math.round(GLIDE/Math.max(pace,SLOWEST)); // Ticks are never quite even.
    }

    /** Keeps the clock running {@code lag} ticks behind {@code sequence}, which was just committed. */
    void runClock(int sequence,int lag) {
        // A clock at rest stays there until the stream is far enough ahead again.
        if(glideFrom<0 && sequence-lag<clockTarget)return;
        // An item change makes the client begin the running glide again halfway through it.
        if(glideFrom>=0 && !itemChanged && sequence-glideFrom<GLIDE_EVERY) {
            if(glides%UNCULL_GLIDES==0 && sequence-glideFrom>=GLIDE_EVERY-UNCULL_TICKS)writeCullBox(0);
            return;
        }
        long now=nanos.getAsLong();
        setProgress(sequence-lag+GLIDE,glideTicks(sequence,now));
        sentAt=now;
        glideFrom=sequence;glides++;
    }
    /** Nothing was committed after {@code sequence}: the clock stops there instead of gliding past. */
    void restClock(int sequence,int lag) {
        if(clockTarget!=sequence)setProgress(sequence,Math.max(1,lag-1));
    }
    /** The clock is a translation target; the client holds it when packets stop. */
    void setProgress(int sequence,int interpolationTicks) {
        if(sequence<0 || sequence>NativePoseStream.MAX_ORBIT_SEQUENCE+GLIDE)throw new IllegalArgumentException("Native progress range");
        glideFrom=-1;clockTarget=sequence;itemChanged=false;
        batch(()->{
            // Minestom sends changed values only, and a viewer that joined has a duration of its own.
            meta.setTransformationInterpolationDuration(-1);
            meta.setTransformationInterpolationDuration(interpolationTicks);
            meta.setTransformationInterpolationStartDelta(0);
            meta.setTranslation(NativeOrbitClock.target(sequence));
            writeCullBox(cullBox);
        });
    }
    private float cullBox;
    /** Vanilla's frustum culling box: {@code size} wide around the carrier and tall from its feet up; zero disables culling. */
    void setCullBox(double size) {
        cullBox=(float)size;
        writeCullBox(cullBox);
    }
    private void writeCullBox(float value) {
        if(meta.getWidth()==value && meta.getHeight()==value)return;
        batch(()->{meta.setWidth(value);meta.setHeight(value);});
    }
    /**
     * Moves the carrier at once; the caller bundles this with the map that has the new origin.
     * @param alsoFor viewers whose updates are held back but who need this move all the same
     */
    void moveTo(Point anchor,Collection<Player> alsoFor) {
        var audience=new LinkedHashSet<Player>(entity.getViewers());audience.addAll(alsoFor);
        entity.moveSilently(new Pos(anchor.x(),anchor.y(),anchor.z()));
        var packet=positionPacket();
        audience.forEach(viewer->{entity.beforeSending.accept(viewer);viewer.sendPacket(packet);});
    }
    private EntityPositionSyncPacket positionPacket() {
        return new EntityPositionSyncPacket(entity.getEntityId(),new PositionPath.Linear(entity.getPosition()),0,0,entity.getHeadRotation(),false);
    }

    // ---- Viewers ----
    void addViewer(Player player) {
        entity.frozen.remove(player);
        entity.addViewer(player);
        refreshGlow(player);
    }
    void removeViewer(Player player){entity.frozen.remove(player);entity.removeViewer(player);}
    /** Spawns the carrier without its item and holds back updates until {@link #unfreezeViewer}. */
    void primeViewer(Player player,int sequence) {
        entity.frozen.add(player);
        entity.addViewer(player);
        sendTarget(player,sequence,0,false);
    }
    /**
     * Shows a primed viewer the model where the others' clock will be a tick from now at the
     * earliest, when {@link #unfreezeViewer} can follow. {@code sequence} is the last committed tick.
     */
    void showViewer(Player player,int sequence){sendViewerTarget(player,glideFrom<0?clockTarget:sequence-1,0);}
    /** Lets the viewer join the others' clock. */
    void unfreezeViewer(Player player,int sequence) {
        sendViewerTarget(player,clockTarget,glideFrom<0?1:glideFrom+GLIDE-sequence-1);
        entity.frozen.remove(player);refreshGlow(player);
    }
    /** The complete current state for one viewer, with its clock at {@code sequence}. */
    void sendViewerTarget(Player player,int sequence,int interpolationTicks){sendTarget(player,sequence,interpolationTicks,true);}
    private void sendTarget(Player player,int sequence,int interpolationTicks,boolean visible) {
        entity.beforeSending.accept(player);
        player.sendPacket(positionPacket());
        var entries=new HashMap<Integer,Metadata.Entry<?>>(entity.getMetadataPacket().entries());
        entries.put(MetadataDef.Display.TRANSLATION.index(),Metadata.Vector3(NativeOrbitClock.target(sequence)));
        entries.put(MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION.index(),Metadata.VarInt(interpolationTicks));
        entries.put(MetadataDef.Display.INTERPOLATION_DELAY.index(),Metadata.VarInt(0));
        if(glowOverrides.containsKey(player.getUuid()))entries.putAll(glowEntries(player));
        if(!visible)entries.put(MetadataDef.ItemDisplay.DISPLAYED_ITEM.index(),Metadata.ItemStack(ItemStack.AIR));
        player.sendPacket(new EntityMetaDataPacket(entity.getEntityId(),entries));
    }

    void setBrightness(int brightness){if(meta.getBrightnessOverride()!=brightness)meta.setBrightnessOverride(brightness);}

    // ---- Glow ----
    /** A null per-viewer colour turns the outline off for that viewer; viewers not listed see the global state. */
    void setGlowing(boolean enabled,int color,Map<UUID,Integer> overrides) {
        boolean globalChanged=glowing!=enabled || glowColor!=color;
        if(!globalChanged && glowOverrides.equals(overrides))return;
        for(Player viewer:entity.getViewers()) {
            var id=viewer.getUuid();
            boolean before=glowOverrides.containsKey(id),after=overrides.containsKey(id);
            if((before || after) && (globalChanged || before!=after || !Objects.equals(glowOverrides.get(id),overrides.get(id))))dirtyGlow.add(id);
        }
        boolean wasGlowItem=glowItem();
        glowing=enabled;glowColor=color;glowOverrides=Collections.unmodifiableMap(new HashMap<>(overrides));
        batch(()->{
            meta.setHasGlowingEffect(enabled);meta.setGlowColorOverride(color);
            if(wasGlowItem!=glowItem())writeItem();
        });
    }
    private void refreshGlow(Player player) {
        if(!glowOverrides.containsKey(player.getUuid()))return;
        dirtyGlow.add(player.getUuid());
        if(batchDepth==0)flushGlow();
    }
    private Map<Integer,Metadata.Entry<?>> glowEntries(Player player) {
        var id=player.getUuid();
        Integer color=glowOverrides.containsKey(id)?glowOverrides.get(id):glowing?(Integer)glowColor:null;
        var flagsEntry=entity.getMetadataPacket().entries().get(MetadataDef.ENTITY_FLAGS.index());
        byte flags=flagsEntry==null?0:(byte)flagsEntry.value();
        return Map.of(MetadataDef.ENTITY_FLAGS.index(),Metadata.Byte((byte)(color==null?flags&~0x40:flags|0x40)),
                MetadataDef.Display.GLOW_COLOR_OVERRIDE.index(),Metadata.VarInt(color==null?-1:color));
    }
    private void flushGlow() {
        if(dirtyGlow.isEmpty())return;
        for(Player player:entity.getViewers())if(dirtyGlow.contains(player.getUuid())) {
            entity.beforeSending.accept(player);
            player.sendPacket(new EntityMetaDataPacket(entity.getEntityId(),glowEntries(player)));
        }
        dirtyGlow.clear();
    }

    void destroy(){entity.remove();}
}
