package ca.atlasengine.multipart.animationpack;

import net.minestom.server.MinecraftServer;
import net.minestom.server.entity.Player;
import net.minestom.server.network.packet.server.play.BundlePacket;
import net.minestom.server.timer.ExecutionType;
import net.minestom.server.timer.TaskSchedule;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelRenderDriver;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Draws one model on the GPU: a single carrier display whose map texture holds the animation. The
 * model's own bone displays stay hidden for as long as this driver is installed; they are never
 * used as a fallback (see {@link GpuPoseStreamer}).
 */
@org.jetbrains.annotations.ApiStatus.Internal
public final class GpuModelRenderer implements ModelRenderDriver {
    private final GenericModelImpl model;
    private final LongSupplier gameTick;
    private final List<ModelBonePartDisplay> bones;
    private final GpuCarrierDisplay display;
    private final GpuPoseStreamer stream;
    private long lastFrameTick=Long.MIN_VALUE;
    private final Set<Player> bundled=new LinkedHashSet<>();
    private boolean bundling;
    private boolean closed,handlerDestroyed;

    /** Install before the model has viewers, so that none of them sees its bone displays. */
    GpuModelRenderer(GenericModelImpl model,AnimationHandlerImpl animations,RuntimePoseDefinition definition,
                     RuntimePoseTransport channel,LongSupplier gameTick) {
        if(!model.getViewers().isEmpty())throw new IllegalStateException("Install before adding model viewers");
        this.model=model;this.gameTick=gameTick;
        bones=model.getParts().stream().filter(ModelBonePartDisplay.class::isInstance).map(ModelBonePartDisplay.class::cast).toList();
        display=new GpuCarrierDisplay(model.getInstance(),model.getPosition());
        try {stream=new GpuPoseStreamer(model,animations,definition,channel,display);}
        catch(RuntimeException failure){display.destroy();throw failure;}
        display.beforeSending(this::openBundle);channel.beforeSending(this::openBundle);
        bones.forEach(bone->bone.setRenderSuppressed(true));
        model.setRenderDriver(this);
    }

    @Override public boolean defersHitboxDrawUntilFrame() { return true; }
    @Override public boolean animationTickAtEnd() { return !closed; }
    @Override public boolean suppressesVisualBones() { return !closed; }
    @Override public int playbackLagTicks() { return closed ? 0 : stream.playbackLagTicks(); }
    /** Ticks of animation published so far; it goes back to zero when the stream restarts. */
    public int publishedSequence() { return stream.publishedSequence(); }
    @Override public boolean replaceable() { return handlerDestroyed; }

    @Override public void prepareTick() {
        long now=gameTick.getAsLong();
        if(!closed && now!=lastFrameTick)stream.prepare(now);
    }

    @Override public void beforeDraw() {
        if(closed)return;
        // Nobody sees it: whoever comes next gets a stream that starts from the pose it has then.
        if(model.getViewers().isEmpty()){stream.unwatched(gameTick.getAsLong());return;}
        // The stream carries exactly one frame per tick. A second draw() in the same tick
        // (ModelEntity redraws when its facing changed, and callers may too) must not publish
        // another one: the change it wanted to show is in the next tick's frame.
        long now=gameTick.getAsLong();
        if(now==lastFrameTick)return;
        lastFrameTick=now;
        // The model's viewer set can outlive a player's connection or their stay in this world.
        for(Player player:List.copyOf(model.getViewers()))
            if(player.isRemoved() || player.getInstance()!=model.getInstance())model.removeViewer(player);
        try {display.update(()->stream.tick(now,()->bundling=true));}
        finally {closeBundle();}
    }
    /** Called before each packet to a player: in most ticks there is none, and then there is no bundle either. */
    private void openBundle(Player player) {
        if(bundling && bundled.add(player))player.sendPacket(new BundlePacket());
    }
    private void closeBundle() {
        bundling=false;
        if(bundled.isEmpty())return;
        bundled.forEach(player->player.sendPacket(new BundlePacket()));
        bundled.clear();
    }

    @Override public void viewerAdded(Player player) { if(!closed)stream.addViewer(player); }
    @Override public void viewerRemoved(Player player) { if(!closed)stream.removeViewer(player); }

    /** The model stays on the GPU in its last pose, and still follows its position until it is destroyed. */
    @Override public boolean animationHandlerDestroyed() {
        if(closed || handlerDestroyed)return !closed;
        handlerDestroyed=true;
        stream.endAnimation();
        // The handler drew the model every tick; nothing else does.
        MinecraftServer.getSchedulerManager().submitTask(()->{
            if(closed)return TaskSchedule.stop();
            model.draw();
            return TaskSchedule.tick(1);
        },ExecutionType.TICK_END);
        return true;
    }

    @Override public void modelDestroyed() {
        if(closed)return;
        closed=true;
        stream.close();display.destroy();
    }
    /** Hands the model back to its bone displays: only for a driver taken off a model that lives on. */
    @Override public void close() {
        if(closed)return;
        modelDestroyed();
        bones.forEach(bone->bone.setRenderSuppressed(false));
    }
}
