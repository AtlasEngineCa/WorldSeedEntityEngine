package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.entity.Player;
import net.minestom.server.network.packet.server.play.BundlePacket;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Writes one model's animation into its map channel, a few ticks ahead of what clients show, and
 * keeps the carrier display and every viewer in step with it. Runs on the instance thread.
 *
 * <p>There is no other renderer to fall back to. When a tick cannot be written the last pose stays
 * on screen, and the stream starts again from the model's current pose.
 */
final class GpuPoseStreamer implements AutoCloseable {
    private static final Logger LOGGER=System.getLogger(GpuPoseStreamer.class.getName());
    /** Failures already logged, as model and message: the same one would repeat every tick. */
    private static final Set<String> REPORTED=ConcurrentHashMap.newKeySet();
    /** Ticks between two restarts of a stream that keeps failing. */
    private static final int RESTART_INTERVAL=20;
    /** Ticks a full ring may refuse new windows before the stream restarts. */
    private static final int MAX_HELD_TICKS=5;
    /** Ticks to wait for viewers to confirm a restart; one that takes longer must not hold up the rest. */
    private static final int RESTART_CONFIRMATION=20;

    private final GenericModelImpl model;
    private final RuntimePoseDefinition definition;
    private final ObservedPoseCache observedPoses;
    private final RuntimePosePredictor predictor;
    private final DisplayInterpolationBudget privateInterpolationBudget;
    private final GpuCarrierDisplay display;
    private final RuntimePoseTransport channel;
    /** Viewers whose client has the legacy pack: they get ordinary item displays of their own. */
    private final Map<Player,PrivateCpuVisuals> privateVisuals=new LinkedHashMap<>();
    /** Viewers whose client has not confirmed the model yet. */
    private final Map<Player,Join> gpuJoins=new LinkedHashMap<>();
    /** Viewers of a model nobody else watches that is still to be started for them: see {@link RuntimePosePredictor#startBudgetLeft}. */
    private final Set<Player> waiting=new LinkedHashSet<>();
    private static final class Join {
        ClientDisplayBarrier barrier;boolean visible;
        Join(ClientDisplayBarrier barrier){this.barrier=barrier;}
    }
    private NativePoseStream nativeStream;
    /** This tick was written to the map, so the clock may run into it. */
    private boolean tickCommitted;
    private String lastNativeSource="held";
    private boolean animationEnded;
    /** Set while viewers have yet to confirm a clock that started again from zero. */
    private ClientDisplayBarrier restartBarrier;
    private long restartedAt,restartAllowedAt=Long.MIN_VALUE;
    private int heldTicks;
    private boolean hidden;

    /** @param channel leased for as long as this object is open */
    GpuPoseStreamer(GenericModelImpl model,AnimationHandlerImpl animations,RuntimePoseDefinition definition,
                    RuntimePoseTransport channel,GpuCarrierDisplay display) {
        this.model=model;this.definition=definition;this.channel=channel;this.display=display;
        observedPoses=new ObservedPoseCache(definition.bones());
        privateInterpolationBudget=new DisplayInterpolationBudget(definition,visualBoneNames(model));
        predictor=new RuntimePosePredictor(model,animations,definition.bones().stream().map(RuntimePoseWindow.Bone::name).toList());
        display.setItem(channel.binding());
        start();
    }

    int publishedSequence(){return nativeStream.sequence();}
    int playbackLagTicks(){return definition.playbackLagTicks();}
    /** The animation handler is gone: keep its last pose, and keep following the model. */
    void endAnimation(){animationEnded=true;}

    // ---- Viewers ----
    private static boolean allowsGpu(Player player){return ModelEngine.getPlayerSettings(player).gpuEnabled();}
    /** Viewers that show the GPU model. */
    Collection<Player> gpuViewers() {
        var viewers=model.getViewers();
        if(privateVisuals.isEmpty() && gpuJoins.isEmpty() && waiting.isEmpty() && viewers.stream().allMatch(GpuPoseStreamer::allowsGpu))return viewers;
        return viewers.stream().filter(p->!gpuJoins.containsKey(p) && !waiting.contains(p) && !privateVisuals.containsKey(p) && allowsGpu(p)).toList();
    }
    /** Viewers still being admitted: their maps are live, though they are not in the audience yet. */
    Collection<Player> joiningViewers(){return gpuJoins.keySet();}

    void addViewer(Player player) {
        if(!allowsGpu(player)){showPrivately(player);return;}
        var audience=gpuViewers();
        if(gpuJoins.isEmpty() && audience.size()==1 && audience.contains(player)) {
            // Nobody else is watching: start again from the current pose, so the viewer never has
            // to catch up with a clock that is already running.
            if(!RuntimePosePredictor.startBudgetLeft()){waiting.add(player);return;}
            long started=System.nanoTime();
            try {
                start();
                display.addViewer(player);
                return;
            } catch(RuntimeException unencodable) { // The running stream still holds the last pose that was.
                LOGGER.log(Level.DEBUG,"Current pose of '"+definition.modelId()+"' cannot be encoded",unencodable);
            } finally {RuntimePosePredictor.spendStart(System.nanoTime()-started);}
        }
        bundle(List.of(player),()->{channel.addViewer(player);display.primeViewer(player,nativeStream.sequence());});
        gpuJoins.put(player,new Join(new ClientDisplayBarrier(List.of(player),1)));
    }
    /** Starts the model for the viewers that wait for it, once a tick has the time. */
    private boolean startWaiting() {
        if(waiting.isEmpty() || !RuntimePosePredictor.startBudgetLeft())return false;
        for(var player:List.copyOf(waiting)){waiting.remove(player);addViewer(player);}
        return true;
    }
    void removeViewer(Player player) {
        waiting.remove(player);
        var join=gpuJoins.remove(player);if(join!=null)join.barrier.close();
        var visuals=privateVisuals.remove(player);if(visuals!=null)visuals.close();
        if(restartBarrier!=null)restartBarrier.remove(player);
        channel.removeViewer(player);display.removeViewer(player);
    }
    private void showPrivately(Player player) {
        privateVisuals.put(player,new PrivateCpuVisuals(model,player,livePoses(),privateInterpolationBudget));
    }
    private Map<String,DisplayPose> livePoses() {
        var poses=new LinkedHashMap<String,DisplayPose>();
        for(var part:model.getParts())if(part instanceof ModelBonePartDisplay bone && bone.getEntity()!=null)poses.put(bone.getName(),bone.privateVisualPose());
        return poses;
    }
    private void updateViewers() {
        for(var player:List.copyOf(model.getViewers())) {
            // The player switched between the GPU pack and the legacy one.
            if(allowsGpu(player)!=privateVisuals.containsKey(player))continue;
            removeViewer(player);addViewer(player);
        }
        for(var entry:List.copyOf(gpuJoins.entrySet())) {
            var viewer=entry.getKey();var join=entry.getValue();
            if(!join.barrier.ready(List.of(viewer)))continue;
            join.barrier.close();
            if(!join.visible) {
                // The client has the whole map by now, so the model may appear.
                bundle(List.of(viewer),()->display.showViewer(viewer,nativeStream.sequence()));
                join.visible=true;join.barrier=new ClientDisplayBarrier(List.of(viewer),1);
            } else {
                gpuJoins.remove(viewer);
                if(restartBarrier!=null)restartBarrier.add(viewer);
                bundle(List.of(viewer),()->display.unfreezeViewer(viewer,nativeStream.sequence()));
            }
        }
        if(!privateVisuals.isEmpty()){var live=livePoses();privateVisuals.values().forEach(visuals->visuals.update(live));}
    }
    /** Encloses one viewer-visible change in a client bundle, even when the action fails. */
    static void bundle(Collection<Player> viewers,Runnable action) {
        viewers.forEach(p->p.sendPacket(new BundlePacket()));
        try {action.run();}finally {viewers.forEach(p->p.sendPacket(new BundlePacket()));}
    }

    // ---- Ticks ----
    /** Nobody watched this tick, so nothing was written and what was planned no longer holds. */
    void unwatched(long now){
        // Its tick counts all the same: the first model somebody sees starts within that tick's budget.
        RuntimePosePredictor.beginTickBudget(model.getInstance(),now);
        discard();if(plan!=null){plan=null;lookaheadState=null;predictor.forget();}}
    /**
     * Writes this tick.
     * @param beforePublish what is sent after it goes into one bundle, so that the map update and the carrier's are one change
     */
    void tick(long now,Runnable beforePublish) {
        RuntimePosePredictor.beginTickBudget(model.getInstance(),now);
        updateViewers();
        if(startWaiting())return; // This tick's pose is the one it started from.
        updateDetail(now);
        display.setBrightness(model.displayBrightness());
        // Scaled to (almost) nothing, as despawn animations do: there is no pose to encode.
        boolean vanished=Math.abs(model.getGlobalScale()/definition.scale())<1d/256;
        display.setHidden(vanished);
        tickCommitted=false;
        try {
            if(vanished)hidden=true;
            else if(hidden){restart(now,beforePublish);hidden=false;}
            else {advance(now,beforePublish);heldTicks=0;}
        } catch(RuntimeException failure) {
            recover(now,beforePublish,failure);
        }
        discard();
        if(!tickCommitted)display.restClock(nativeStream.sequence(),definition.playbackLagTicks());
    }
    private void advance(long now,Runnable beforePublish) {
        channel.pruneViewers();
        if(needsReanchor()) {
            NativePoseStream moved;
            try {moved=nativeStream.reanchored(carrierAnchor(model.getPosition()));}
            catch(NativeRootFrame.TranslationRange historyOutsideNewOrigin) {
                // The path so far does not fit at the destination, so it cannot be kept.
                restart(now,beforePublish);return;
            }
            beforePublish.run();
            moved.publishTo(channel);moveCarrier(moved.anchor());nativeStream=moved;display.setCullBox(cullBox());
        }
        nativeStream.retireBeforeCommittedFloor();
        publishGlow(beforePublish);publishAppearance(beforePublish);
        if(restartBarrier!=null) {
            // The next target must not be merged with the clock's step back to zero.
            if(!restartBarrier.ready(gpuViewers()) && now-restartedAt<RESTART_CONFIRMATION)return;
            restartBarrier.close();restartBarrier=null;
        }
        if(nativeStream.exhausted()){restart(now,beforePublish,nativeStream.restartHeld());return;}
        publishTick(beforePublish);
    }
    /** Keeps the last pose on screen and, unless the ring is only full for a moment, starts again. */
    private void recover(long now,Runnable beforePublish,RuntimeException failure) {
        discard();predictor.dropFollowing();plan=null;
        if(failure instanceof NativePoseStream.HistoryPressure && ++heldTicks<MAX_HELD_TICKS)return;
        if(REPORTED.add(definition.modelId()+": "+failure.getMessage()))
            LOGGER.log(Level.WARNING,"Model '"+definition.modelId()+"' holds its last pose on the GPU while its stream restarts: "+failure.getMessage(),failure);
        if(now<restartAllowedAt)return;
        restartAllowedAt=now+RESTART_INTERVAL;
        try {restart(now,beforePublish);}
        catch(RuntimeException unencodable){LOGGER.log(Level.DEBUG,"Current pose of '"+definition.modelId()+"' cannot be encoded either",unencodable);}
    }

    // ---- Starting and restarting the stream ----
    /** Starts the stream at the current pose for an audience that has not seen it yet. */
    private void start() {
        discard();
        nativeStream=pinned(newStream(predictor.observed()));
        if(restartBarrier!=null){restartBarrier.close();restartBarrier=null;}
        moveCarrier(nativeStream.anchor());
        display.setBrightness(model.displayBrightness());
        publishGlow(()->{});publishAppearance(()->{});
        publishWhole(nativeStream);
        for(var viewer:gpuViewers())channel.addViewer(viewer);
        display.setProgress(0,0);
    }
    private void restart(long now,Runnable beforePublish) {
        discard();
        restart(now,beforePublish,pinned(newStream(predictor.observed())));
    }
    /** Starts the clock again at zero for viewers that are watching. */
    private void restart(long now,Runnable beforePublish,NativePoseStream restarted) {
        discard();
        beforePublish.run();
        publishGlow(beforePublish);publishAppearance(beforePublish);
        publishWhole(restarted);
        if(!restarted.anchor().samePoint(nativeStream.anchor()))moveCarrier(restarted.anchor());
        display.setProgress(0,0);
        // Joining viewers do not get display updates, but their map has the new clock already.
        gpuJoins.forEach((viewer,join)->{if(join.visible)display.sendViewerTarget(viewer,0,0);});
        nativeStream=restarted;plan=null;lookaheadState=null;lastNativeSource="held";
        if(restartBarrier!=null)restartBarrier.close();
        restartBarrier=new ClientDisplayBarrier(List.copyOf(gpuViewers()),definition.playbackLagTicks()+1);
        restartedAt=now;
    }
    private void publishWhole(NativePoseStream stream) {
        channel.beginBatch();
        try {stream.publishRootTrack(channel);channel.replaceNativeWindows(stream.encode());}finally {channel.endBatch();}
    }
    /**
     * Moves the carrier to a new anchor, for joining viewers too. The display holds back their
     * updates until they are admitted, but they get every map update and may already see the
     * model; with the new anchor in the map and the carrier at the old one they would see it at
     * the wrong time and height until then.
     */
    private void moveCarrier(Point anchor){display.moveTo(anchor,gpuJoins.keySet());}
    /** A stream is created at the model; move it to where the carrier is pinned. */
    private NativePoseStream pinned(NativePoseStream stream) {
        if(!culling())return stream;
        var lowered=stream.reanchored(carrierAnchor(model.getPosition()));
        display.setCullBox(cullBox());
        return lowered;
    }
    private NativePoseStream newStream(PoseSnapshot initial) {
        plan=null;lookaheadState=null;
        try {return new NativePoseStream(definition,initial,null);}
        catch(RuntimePoseWindow.FixedRange range) {
            // The pose may already be beyond the sample codec's range. A compiled rate-zero
            // expression can hold the same pose.
            var fit=predictor.fitExpressions(definition);
            if(fit==null)throw range;
            return new NativePoseStream(definition,initial,fit.window().frozenBoundary(0));
        }
    }

    // ---- Appearance ----
    private int glowOffset(){return NativeBoneGlow.offset(definition.bones().size(),definition.nativeBandBytes());}
    private NativeBoneGlow boneGlow;
    private long glowAppearance=-1;
    /** Bone outlines are drawn by the shader; the carrier only has to be marked as glowing. */
    private void publishGlow(Runnable beforePublish) {
        long revision=model.appearanceRevision();
        if(boneGlow==null || revision!=glowAppearance) {
            glowAppearance=revision;
            boneGlow=NativeBoneGlow.capture(model,definition.bones(),definition.palette());
        }
        channel.setNativeGlow(boneGlow,glowOffset(),beforePublish);
        display.setGlowing(boneGlow.enabled(),0xffffff,boneGlow.carrierOverrides());
    }
    private static final Set<String> COMPILED_STATES=Set.of("normal","hit","invisible");
    private long publishedAppearance=-1;
    /** Per-bone visibility and tint flags, re-encoded only after an appearance change. */
    private void publishAppearance(Runnable beforePublish) {
        long revision=model.appearanceRevision();
        if(revision==publishedAppearance)return;
        for(var part:model.getParts())if(part instanceof ModelBonePartDisplay bone && !COMPILED_STATES.contains(bone.getRenderState())
                && REPORTED.add(definition.modelId()+" state "+bone.getRenderState()))
            ca.atlasengine.multipart.ConfigProblem.report("Model '"+definition.modelId()+"': texture state '"+bone.getRenderState()+"' is not in the GPU pack; drawing the normal texture");
        channel.setNativeAppearance(definition.bones(),model,definition.palette(),beforePublish);
        publishedAppearance=revision;
    }

    // ---- Level of detail and the carrier's place ----
    private int detailLevel;
    /** Distance to the nearest GPU viewer, or to the camera it watches through, refreshed with the level of detail. */
    private double nearestViewer=Double.POSITIVE_INFINITY;
    /**
     * The client rebuilds every vertex of every visible model on its render thread each frame,
     * which is what limits its frame rate in a crowd. A model no viewer is near is drawn
     * without its smallest cubes, and a step coarser at each further multiple of the detail
     * distance. The carrier is shared by all viewers, so the nearest decides.
     */
    private void updateDetail(long now) {
        if((now&3)!=0)return;
        double nearest=Double.POSITIVE_INFINITY;var at=model.getPosition();
        for(var viewer:gpuViewers())nearest=Math.min(nearest,MapUploadViewer.carrier(viewer).getPosition().distance(at));
        nearestViewer=nearest;
        int levels=channel.binding().detailLevels();
        double distance=model.getDetailDistance();
        if(levels==0 || distance<=0) {
            if(detailLevel!=0){detailLevel=0;display.setDetail("");}
            return;
        }
        double first=distance*Math.max(.25,Math.abs(model.getGlobalScale()));
        int level=detailLevel;
        // A tenth of slack each way, so a viewer at a boundary does not make the model flicker.
        while(level<levels && nearest>first*(level+1)*1.1)level++;
        while(level>0 && nearest<first*level*.9)level--;
        if(level!=detailLevel){detailLevel=level;display.setDetail(level==0?"":"_l"+level);}
    }
    /**
     * The carrier stays put while the shader moves the model, and vanilla culls a display by a
     * box at the carrier. {@link ca.atlasengine.multipart.GpuSettings#getCullDistance} is how far
     * the model may move before the carrier is placed again, and so how far that box reaches.
     * Without culling the carrier is placed again every 32 blocks and never culled.
     */
    private static boolean culling(){return ca.atlasengine.multipart.GpuSettings.getCullDistance()>0;}
    private static double reanchorDistance() {
        double distance=ca.atlasengine.multipart.GpuSettings.getCullDistance();
        return distance>0?Math.clamp(distance,2,24):32;
    }
    /** Largest radius the model has reached, in blocks, with some slack. */
    private double cullRadius;
    /** How far below the model the carrier was last placed. */
    private double anchorDrop;
    private boolean radiusGrew;
    /**
     * Where to pin the carrier for a model at {@code position}. The culling box starts at the
     * carrier's feet and only reaches upwards, so the carrier goes below the model, as far as
     * {@link #carrierDrop} allows.
     */
    private Point carrierAnchor(Point position) {
        radiusGrew=false;
        anchorDrop=culling()?carrierDrop(position.y(),reanchorDistance()+cullRadius):0;
        return position.sub(0,anchorDrop,0);
    }
    /**
     * How far below a model at height {@code y} the carrier may go, given that {@code wanted}
     * blocks would cover everything the model can reach. The client only draws an entity whose
     * own 16-block chunk section it has built, and it never builds a section buried in solid
     * blocks. The section the model is in is the only one known to be built, so the carrier
     * stays inside it: a model standing on thick ground would otherwise vanish.
     */
    static double carrierDrop(double y,double wanted) {
        return Math.max(0,Math.min(wanted,y-Math.floor(y/16)*16));
    }
    private double cullBox(){return culling()?2*(reanchorDistance()+cullRadius):0;}
    private boolean needsReanchor() {
        if(culling()) {
            double radius=nativeStream.radiusBound()*Math.abs(model.getGlobalScale())/4;
            if(radius>cullRadius){cullRadius=radius*1.25+.25;radiusGrew=true;}
        }
        var anchor=nativeStream.anchor();
        // Below the carrier the model is outside the culling box, and may be in another section.
        if(culling() && model.getPosition().y()<anchor.y())return true;
        return radiusGrew || model.getPosition().distanceSquared(anchor.x(),anchor.y()+anchorDrop,anchor.z())>=reanchorDistance()*reanchorDistance();
    }
    /**
     * Moving the carrier rewrites every window's header, a map change of its own. When a curve
     * is written anyway, a model whose predicted path leaves the carrier's reach before the
     * curves written with it have played moves the carrier now, so the two are one change. The
     * carrier goes to the middle of that path, below its lowest point, so the model stays in
     * reach until the next curve is written.
     */
    private void reanchorEarly(int planEnd) {
        if(!culling())return;
        var anchor=nativeStream.anchor();var at=model.getPosition();
        double reach=reanchorDistance(),centreY=anchor.y()+anchorDrop;
        var path=nativeStream.plannedPath(planEnd);
        boolean leaves=at.distanceSquared(anchor.x(),centreY,anchor.z())>=reach*.6*reach*.6;
        for(var point:path)if(point.y()<anchor.y() || point.distanceSquared(anchor.x(),centreY,anchor.z())>=reach*reach*.9){leaves=true;break;}
        if(!leaves || at.y()<anchor.y())return;
        // The middle of the path's extent. Where the path is too long for one carrier, or the
        // carrier could not go below its lowest point, it goes to the model as before.
        double minX=at.x(),maxX=at.x(),minY=at.y(),maxY=at.y(),minZ=at.z(),maxZ=at.z();
        for(var point:path) {
            minX=Math.min(minX,point.x());maxX=Math.max(maxX,point.x());minY=Math.min(minY,point.y());
            maxY=Math.max(maxY,point.y());minZ=Math.min(minZ,point.z());maxZ=Math.max(maxZ,point.z());
        }
        Point centre=new net.minestom.server.coordinate.Vec((minX+maxX)/2,(minY+maxY)/2,(minZ+maxZ)/2);
        boolean fits=centre.y()-carrierDrop(centre.y(),reach+cullRadius)<=minY && at.distanceSquared(centre)<reach*reach*.9;
        for(var point:path)if(point.distanceSquared(centre)>=reach*reach*.9){fits=false;break;}
        if(!fits || model.getInstance()==null || !model.getInstance().isChunkLoaded(centre))centre=at;
        NativePoseStream moved;
        try {moved=nativeStream.reanchored(carrierAnchor(centre));}
        catch(NativeRootFrame.TranslationRange historyOutsideNewOrigin){return;} // Left to the regular reanchor.
        moveCarrier(moved.anchor());nativeStream=moved;display.setCullBox(cullBox());
    }

    // ---- Look-ahead commits ----
    /** A bone curve published ahead of playback, with the source poses it predicted per tick. */
    private record Plan(int start,int end,long revision,long proceduralRevision,PoseSnapshot[] expected,boolean constant,int loopPeriod) {}
    /**
     * A plan from {@code start} through the poses predicted for each of its ticks. It is
     * constant, and holds past its end, only when {@code settled}: no animation boundary lies ahead.
     */
    private static Plan plan(int start,RuntimePosePredictor.State state,PoseSnapshot[] expected,boolean settled) {
        boolean constant=settled;
        for(int tick=1;tick<expected.length;tick++)constant&=expected[tick].localCacheKey().equals(expected[0].localCacheKey());
        return new Plan(start,start+expected.length-1,state.revision(),state.proceduralRevision(),expected,constant,0);
    }
    private Plan plan;
    private RuntimePosePredictor.State lookaheadState;
    private int proceduralChurn;

    private static boolean sameLocal(PoseSnapshot a,PoseSnapshot b,double tolerance) {
        if(!a.boneNames().equals(b.boneNames()))return false;
        for(String name:a.boneNames()) {
            var x=a.local(name);var y=b.local(name);
            if(x.translation().distance(y.translation())>tolerance || x.rotation().distance(y.rotation())>tolerance
                    || x.scale().distance(y.scale())>tolerance || x.pivot().distance(y.pivot())>tolerance)return false;
        }
        return true;
    }
    /** One tick of straight motion between two received poses, or null when no slot can hold it. */
    static RuntimePoseWindow bridge(RuntimePoseDefinition definition,ObservedPoseCache observed,PoseSnapshot from,PoseSnapshot to) {
        // Where the ring also works with full-size slots a bridge may use one, as curves do:
        // holding a pose instead shows as a hard cut.
        byte[] palette=definition.palette();int capacity=RuntimePosePredictor.slotCapacity(definition);
        try {
            var linear=observed.window(from,to);
            if(linear.fits(palette,capacity))return linear;
            var simple=linear.simplifyForCapacity(linear::pose,palette,capacity);
            if(simple!=null)return simple.window();
            // A bridge a little over the error budget is closer to the animation than a held pose.
            var closest=linear.closestForCapacity(palette,capacity);if(closest!=null)return closest;
            var held=observed.window(to,to);
            return held.fits(palette,capacity)?held:null;
        } catch(UnsupportedOperationException tooFast){return null;}
    }
    /** The longest bone curve from the current state that fits a slot; one tick when it cannot be longer. */
    private RuntimePoseWindow lookaheadWindow(boolean continues) {
        var ahead=predictor.fitAhead(definition,RuntimePoseWindow.MAX_TICKS,continues);
        return ahead!=null?ahead:predictor.fitPreferred(definition).window();
    }
    /** What {@link #publishTick} sends this tick. Changes nothing but this model's own stream and plan. */
    private Step workOut(RuntimePosePredictor.State state) {
        var committed=nativeStream.committed();
        int next=nativeStream.sequence()+1;
        // Nothing that shapes future motion changed since the plan was made (no animation call,
        // no procedural input, no render state), so this tick's pose is the one it predicted.
        // Capturing the rig again to confirm that would cost more than the rest of the tick.
        // That includes the tick the plan ends on, and every tick of a plan in which nothing moves.
        boolean constantCentered=plan!=null && plan.constant() && (state.root().equals(committed.root()) || next<plan.end()+360);
        boolean undisturbed=!animationEnded && plan!=null && lookaheadState!=null && (constantCentered || plan.loopPeriod()>0 || next<=plan.end())
                && state.revision()==plan.revision() && state.proceduralRevision()==plan.proceduralRevision()
                && state.renderState().equals(lookaheadState.renderState());
        PoseSnapshot current;
        if(undisturbed) {
            int expectedIndex=plan.loopPeriod()>0
                    ?Math.floorMod(next-plan.start(),plan.loopPeriod())
                    :Math.min(next-plan.start(),plan.expected().length-1);
            current=plan.expected()[expectedIndex].withRoot(state.root());
            assert sameLocal(predictor.observed(),current,1e-6):"Undisturbed plan for "+definition.modelId()+" ("+plan.start()+".."+plan.end()
                    +") diverged from the animation at sequence "+next+": "+NativePoseStream.difference(predictor.observed(),current);
        } else current=predictor.observed();
        boolean localChanged=!undisturbed && !current.localCacheKey().equals(committed.localCacheKey());
        boolean moved=localChanged || undisturbed && !plan.constant() || !current.root().equals(committed.root());
        int planCheckIndex=plan==null?0:plan.loopPeriod()>0
                ?Math.floorMod(next-plan.start(),plan.loopPeriod())
                :Math.min(Math.max(0,next-plan.start()),plan.expected().length-1);
        boolean predicted=undisturbed || plan!=null && (plan.loopPeriod()>0 || next<=plan.end()) && sameLocal(current,plan.expected()[planCheckIndex],1e-6);
        boolean planHolds=undisturbed?constantCentered || plan.loopPeriod()>0 || next<plan.end()
                :!animationEnded && plan!=null && state.revision()==plan.revision() && state.proceduralRevision()==plan.proceduralRevision()
                && (plan.constant()?!localChanged && (!moved || next<plan.end()+360):predicted && (plan.loopPeriod()>0 || next<plan.end()));
        // The plan was played to its end as predicted: what follows is the same for every model
        // that shared it.
        boolean continues=undisturbed && !planHolds;
        RuntimePoseWindow past=null,ahead=null;var following=new ArrayList<RuntimePoseWindow>(NativePoseStream.MAX_FOLLOWING);
        var plans=new ArrayList<Plan>(NativePoseStream.MAX_FOLLOWING+1);String source=lastNativeSource;
        RuntimePosePredictor.PeriodicCycle periodicLoop=null;
        if(planHolds) {
            if(plan.constant() && !moved)return null; // Nothing animates and nothing moved: send nothing.
        } else {
            boolean proceduralOnly=lookaheadState!=null && state.onlyProceduralChange(lookaheadState);
            // Motion the published curve does not describe is bridged from the last committed
            // pose, as a client interpolating entity updates would: both when nothing was
            // predicted and when a prediction was interrupted (a new animation started). The
            // playback buffer guarantees the bridge arrives before the clock reaches it.
            // An interrupted prediction is bridged even when the pose did not change (a pause,
            // a stop): its curve would otherwise keep moving for this tick and then snap back.
            // The same holds when no plan is in force but an unfinished curve is still the
            // newest window (a fit was refused, or the stream idled after an interruption).
            if(localChanged && (plan==null || proceduralOnly) || plan!=null && !predicted
                    || plan==null && nativeStream.curveContinues()) {
                past=bridge(definition,observedPoses,committed,current);
            }
            plan=null;
            // An input that user code changes every tick (a head following a player) makes any
            // prediction worthless one tick later. After two such ticks in a row, stop fitting
            // curves and send observed poses until the input rests.
            proceduralChurn=proceduralOnly?proceduralChurn+1:0;
            predictor.beginSampling();
            try {
                boolean predictable=!animationEnded && proceduralChurn<2,wanted=predictable;
                if(predictable) {
                    try {ahead=lookaheadWindow(continues);}
                    catch(RuntimePosePredictor.UnboundedSampling observedInputs){predictable=false;}
                    // Motion no curve can describe within tolerance (a spike, a very fast step) is
                    // sent as observed poses for this tick, like motion that cannot be predicted.
                    catch(UnsupportedOperationException rejected){predictable=false;}
                }
                if(predictable) {
                    var expected=predictor.aheadPoses(ahead.duration());
                    // Equal poses only mean nothing animates when no keyframe or blend lies ahead:
                    // a walk can hold still for a tick before it moves.
                    boolean settled=!Double.isFinite(predictor.nextBoundary(0));
                    plan=plan(next,state,expected,settled);plans.add(plan);
                    if(!plan.constant() && nativeStream.canStartPeriodicLoop()) {
                        periodicLoop=predictor.periodicCycle(definition,nativeStream.slotCount()-4);
                    }
                    // The curves after this one go into the same map change, so the map changes
                    // once per batch. Keep >= 3 ring generations spare for sudden interruption
                    // bridges (past + ahead). A still pose or periodic loop needs no more curves.
                    int maxFollow=Math.min(NativePoseStream.MAX_FOLLOWING,Math.max(1,nativeStream.slotCount()-4));
                    int offset=ahead.duration();
                    while(periodicLoop==null && !plan.constant() && following.size()<maxFollow && offset<=NativePoseStream.MAX_PREFETCH_DELAY) {
                        var curve=predictor.fitFollowing(definition,offset,RuntimePoseWindow.MAX_TICKS);
                        if(curve==null)break;
                        var more=predictor.followingPoses(offset,curve.duration());
                        var longer=Arrays.copyOf(expected,expected.length+more.length-1);
                        System.arraycopy(more,1,longer,expected.length,more.length-1);
                        expected=longer;following.add(curve);offset+=curve.duration();
                        plan=plan(next,state,expected,settled);plans.add(plan);
                    }
                    source=ahead.hasExpressions()?"compiled":ahead.hasPiecewise()?"piecewise":"sampled";
                } else {
                    // Too late for this tick, but the curve that starts at the next one can be ready by then.
                    if(wanted)predictor.requestAhead(definition,1,RuntimePoseWindow.MAX_TICKS);
                    if(!moved && past==null)return null; // An unpredictable source that did not change this tick.
                    source="observed";
                }
            } finally {predictor.endSampling();}
        }
        return new Step(nativeStream,state,next,current,past,ahead,following,plans,periodicLoop,source);
    }
    /** What one tick sends. Null when that is nothing. */
    private record Step(NativePoseStream stream,RuntimePosePredictor.State state,int next,PoseSnapshot current,RuntimePoseWindow past,RuntimePoseWindow ahead,
                        ArrayList<RuntimePoseWindow> following,List<Plan> plans,RuntimePosePredictor.PeriodicCycle periodicLoop,String source) {}

    /** This tick, worked out before the models' own ticks began, and what it was worked out from: to go back to if that is not so any more. */
    private boolean prepared;
    private Step preparedStep;
    private NativePoseStream preparedStream;
    private RuntimePosePredictor.State preparedState;
    private Plan planBefore;
    private int churnBefore;
    /**
     * Works this tick out ahead of {@link #tick}, on any thread: it changes nothing but this model's own stream and sends
     * nothing. {@link #tick} works it out itself when anything about the model has changed by then.
     */
    void prepare(long now) {
        discard();
        if(hidden || !waiting.isEmpty() || restartBarrier!=null || animationEnded || nativeStream.exhausted() || model.getViewers().isEmpty())return;
        RuntimePosePredictor.beginTickBudget(model.getInstance(),now);
        nativeStream.retireBeforeCommittedFloor();
        planBefore=plan;churnBefore=proceduralChurn;predictor.mark();
        preparedStream=nativeStream;preparedState=predictor.state();prepared=true;
        try {preparedStep=workOut(preparedState);}
        catch(RuntimeException again){discard();} // It fails again where that is dealt with.
    }
    private void discard() {
        if(!prepared)return;
        prepared=false;preparedStep=null;preparedStream=null;preparedState=null;
        plan=planBefore;planBefore=null;proceduralChurn=churnBefore;predictor.backToMark();
    }

    /**
     * One server tick of a root-track stream. Bone motion is published as far ahead as it can
     * be predicted and is only replaced when the animation state changes; the root is written
     * as this tick's key. Playback runs {@code playbackLagTicks} behind, so a replacement
     * always arrives before the client reaches the tick it changes.
     */
    private void publishTick(Runnable beforePublish) {
        var state=predictor.state();
        Step step;
        if(prepared && preparedStream==nativeStream && preparedState.equals(state)) {
            step=preparedStep;prepared=false;preparedStep=null;preparedStream=null;preparedState=null;planBefore=null;
        } else {discard();step=workOut(state);}
        if(step==null)return;
        int next=step.next();var current=step.current();var past=step.past();var ahead=step.ahead();var following=step.following();
        var plans=step.plans();var periodicLoop=step.periodicLoop();var source=step.source();
        nativeStream.viewerDistance(nearestViewer);
        try {
            boolean publishedLoop=false;
            if(periodicLoop!=null) {
                try {
                    nativeStream.advancePeriodicLoop(current,past,periodicLoop.windows(),periodicLoop.period());
                    plan=new Plan(next,Integer.MAX_VALUE,state.revision(),state.proceduralRevision(),periodicLoop.expected(),false,periodicLoop.period());
                    publishedLoop=true;
                } catch(NativePoseStream.HistoryPressure | NativePoseStream.DenseOverflow loopDidNotFit) {
                    // Fall through to ordinary advance until old history retires.
                }
            }
            if(!publishedLoop) {
                try {
                    // Without room for every prefetched curve, publish as many as fit.
                    for(;;) {
                        try {nativeStream.advance(current,past,ahead,following);break;}
                        catch(NativePoseStream.HistoryPressure full) {
                            if(following.isEmpty()){predictor.dropFollowing();throw full;}
                            following.removeLast();plan=plans.get(following.size());
                        }
                    }
                    if(ahead!=null)predictor.keepFollowing(following.size());
                }
                catch(NativePoseStream.HistoryPressure bridgeDoesNotFit) {
                    // Prefer the observed bridge (`past`) over the future curve (`ahead`): dropping
                    // `past` would leave a permanent 1-tick gap, whereas dropping `ahead` simply
                    // defers the next curve by one tick until older history retires.
                    plan=null;predictor.dropFollowing();
                    try {nativeStream.advance(current,past,null);}
                    catch(NativePoseStream.HistoryPressure full) {
                        try {nativeStream.advance(current,null,ahead);}
                        catch(NativePoseStream.HistoryPressure stillFull){nativeStream.advance(current,null,null);}
                    }
                }
            }
        }
        catch(RuntimeException failure){predictor.dropFollowing();plan=null;throw failure;}
        lastNativeSource=source;lookaheadState=state;
        // What follows is fitted while this plays.
        if(ahead!=null && (plan==null || !plan.constant() && plan.loopPeriod()==0))
            predictor.requestAhead(definition,plan==null?1:plan.end()-plan.start(),RuntimePoseWindow.MAX_TICKS);
        // The carrier move must reach the client in the same bundle as the map it pairs with:
        // sent on its own it can be applied a frame before the map, and for that frame the
        // shader reads the clock and root against the old origin, so the model jumps.
        beforePublish.run();
        if(ahead!=null && plan!=null)reanchorEarly(Math.min(plan.end(),nativeStream.sequence()+40));
        nativeStream.publishTo(channel);
        display.runClock(nativeStream.sequence(),definition.playbackLagTicks());
        tickCommitted=true;
    }

    /** Bones that currently own a client item display. */
    static Set<String> visualBoneNames(GenericModelImpl model) {
        return model.getParts().stream().filter(b->b instanceof ModelBonePartDisplay part && part.getEntity()!=null).map(b->b.getName()).collect(java.util.stream.Collectors.toSet());
    }
    /** Runtime-pack bones that currently own a client item display; must equal {@link #visualBoneNames}. */
    static Set<String> declaredVisualBoneNames(RuntimePoseDefinition definition,GenericModelImpl model) {
        return definition.bones().stream().map(RuntimePoseWindow.Bone::name).filter(name->model.getPart(name) instanceof ModelBonePartDisplay part && part.getEntity()!=null).collect(java.util.stream.Collectors.toSet());
    }

    @Override public void close() {
        observedPoses.clear();
        gpuJoins.values().forEach(join->join.barrier.close());gpuJoins.clear();waiting.clear();
        privateVisuals.values().forEach(PrivateCpuVisuals::close);privateVisuals.clear();
        if(restartBarrier!=null){restartBarrier.close();restartBarrier=null;}
        channel.close();
    }
}
