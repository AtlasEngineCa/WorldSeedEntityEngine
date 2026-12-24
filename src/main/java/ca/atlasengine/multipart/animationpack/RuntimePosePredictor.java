package ca.atlasengine.multipart.animationpack;

import ca.atlasengine.multipart.GpuSettings;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.animations.BoneAnimation;
import ca.atlasengine.multipart.animations.ModelAnimation;
import ca.atlasengine.multipart.animations.ModelAnimationClassic;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.model_bones.PoseSource;

import java.util.*;

/**
 * Read-only adapter for the engine's live animation channels. It preserves handler ownership of
 * playback, callbacks and effects. Supports fractional sampling of standard channels, weights,
 * masks, pause/reverse, head overrides and procedural local transforms. External inputs and root
 * state are held at their current values; callers must invalidate future windows when they change.
 * Unknown custom channel/blend predictors fail explicitly instead of silently sampling integers.
 */
@org.jetbrains.annotations.ApiStatus.Internal
public final class RuntimePosePredictor {
    /** Null in a {@link #frozen} copy, which is what other threads fit from. */
    private final GenericModelImpl model;
    private final AnimationHandlerImpl animations;
    private final List<String> names;
    private List<? extends PoseSource> bones;
    private PoseSnapshot.Rig rig;
    private long resolvedRevision = Long.MIN_VALUE;

    public record State(long revision, PoseSnapshot.Root root, String renderState, long proceduralRevision) {
        boolean onlyProceduralChange(State previous) {
            long inputs=proceduralRevision-previous.proceduralRevision;
            return inputs!=0 && revision-previous.revision==inputs && renderState.equals(previous.renderState);
        }
    }

    /** Captures future-motion mutations separately from ordinary clock/weight advancement. */
    public State state() {
        if(model==null)return frozenState;
        return new State(model.posePredictionRevision(),PoseSnapshot.Root.capture(model),model.getRenderState(),model.proceduralPoseRevision());
    }

    public RuntimePosePredictor(GenericModelImpl model, AnimationHandlerImpl animations, Collection<String> names) {
        this.model=Objects.requireNonNull(model);this.animations=Objects.requireNonNull(animations);
        this.names=List.copyOf(names);
        refreshBones();
    }

    private void refreshBones() {
        if (model==null || resolvedRevision == model.posePredictionRevision()) return;
        var bones=new LinkedHashSet<ModelBoneImpl>();
        // In the order asked for, so that poses and curves of a rig have the same one.
        for(String name:names) {
            if (!(model.getPart(name) instanceof ModelBoneImpl bone))
                throw new UnsupportedOperationException("Missing standard pose bone: "+name);
            bones.add(bone);
        }
        for(var bone:List.copyOf(bones)) {
            var chain=Collections.newSetFromMap(new IdentityHashMap<ModelBoneImpl,Boolean>());
            for(ModelBoneImpl current=bone;current!=null;) {
                if(!chain.add(current))throw new IllegalArgumentException("Cycle in pose hierarchy");
                bones.add(current);
                var parent=current.getParent();
                if(parent!=null && !(parent instanceof ModelBoneImpl))
                    throw new UnsupportedOperationException("Custom parent needs an explicit predictor");
                current=(ModelBoneImpl)parent;
            }
        }
        if(bones.isEmpty())throw new IllegalArgumentException("Empty pose hierarchy");
        var parents=new HashMap<String,String>();
        for(var bone:bones)if(bone.getParent()!=null)parents.put(bone.getName(),bone.getParent().getName());
        rig=new PoseSnapshot.Rig(bones.stream().map(ModelBoneImpl::getName).toList(),parents);
        this.bones=List.copyOf(bones);
        resolvedRevision=model.posePredictionRevision();
    }

    /** Current server inputs need no future-channel or blend predictor. */
    public PoseSnapshot observed() {
        refreshBones();return capture(state().root(),0,BoneAnimation::weight);
    }
    /** This tick as compiled programs, or null when some channel has none. */
    RuntimePoseWindow.Fit fitExpressions(RuntimePoseDefinition definition) {
        var candidate=expressionCandidate(definition,1);
        return candidate==null?null:candidate.validated(this::sample);
    }
    /**
     * The cheapest bone curve per tick that starts at the current state and spans more than one
     * tick, or null when only one-tick encodings apply. Cached per repeated phase.
     * @param continues the window returned by the previous call has been played to its end and
     *                  nothing changed the animation meanwhile. What follows a shared window is
     *                  the same for every model that played it, so once one of them has worked
     *                  it out the others take it without building a key or capturing a pose.
     */
    RuntimePoseWindow fitAhead(RuntimePoseDefinition definition,int maximumTicks,boolean continues) {
        refreshBones();var current=state();
        double scale=Math.abs(current.root().scale());
        var source=continues?currentFit:null;
        if(source!=null) {
            var next=source.successor;
            if(next!=null && next.window!=null && next.scale==scale && next.definition==definition && !fitAgain(next)) {
                FIT_COUNTERS[1].increment();currentFit=next;currentShift=shift;
                return next.window.withRoot(current.root());
            }
        }
        // A loop repeats its phases, so its validated windows repeat too. The validation
        // error scales with the root, so an entry is only reused at the same scale.
        var motion=fitKey(List.of(),0,-maximumTicks);var key=motion==null?null:new PreferredKey(definition,motion);
        // Other instances of this model in the same phase and pose have the same future. Fitting
        // is the expensive part of a tick, so a crowd fits each window once, not once per model.
        var shared=key==null?null:new SharedKey(definition,motion,sample(0).localCacheKey(),scale);
        var known=shared==null?null:SHARED_AHEAD.get(shared);
        if(model!=null)FIT_COUNTERS[shared==null?0:known!=null?1:2].increment();
        // Fitted in an earlier run of the server.
        var file=known==null && shared!=null?CurveFile.current():null;
        var stored=file==null?null:file.key(definition,-maximumTicks,motion.motion().keys,sample(0),scale);
        if(stored!=null) {
            var curve=file.get(stored,definition,sample(0));
            if(curve!=null)known=SHARED_AHEAD.merge(shared,new SharedFit(definition,curve.window(),false,scale),SharedFit::better);
        }
        SharedFit fit;
        // An entry fitted without knots for lack of budget is used as it is, and fitted again
        // when a later tick can afford the knots.
        if(known!=null && !fitAgain(known))fit=known;
        else {
            // Only a real fit costs time. A crowd in one phase is served by the first model's
            // fit through the cache above; refusing them for lack of budget would leave them
            // sending every tick as observed poses for as long as the crowd exists.
            if(model!=null) {
                if(!fitBudgetLeft()) {
                    if(file!=null)file.count(definition.modelId(),clip(),false);
                    FIT_COUNTERS[3].increment();currentFit=null;throw new UnboundedSampling();
                }
                nextBoundary(0);sample(1); // A source without a predictor fails here, before it costs more.
            }
            knotsDeferred=cutShort=shutOff=false;
            long started=System.nanoTime();RuntimePoseWindow window;
            try {window=rateLimited(definition,fitAheadUncached(definition,maximumTicks),maximumTicks);}
            finally {spend(started);}
            fit=new SharedFit(definition,window,knotsDeferred,scale);fit.shutOff=shutOff;
            if(stored!=null && !cutShort)file.put(stored,new CurveFile.Curve(window,null,null));
            if(file!=null)file.count(definition.modelId(),clip(),stored!=null && !cutShort);
            // Another thread may have been as fast; everyone goes on from the same one.
            if(shared!=null)fit=SHARED_AHEAD.merge(shared,fit,SharedFit::better);
        }
        if(source!=null && shared!=null)source.successor=fit;
        currentFit=fit;currentShift=shift;
        return fit.window==null?null:fit.window.withRoot(current.root());
    }
    /** The clip that shapes most of this pose, for {@link CurveFile#contents}. */
    private String clip() {
        return playing().stream().max(Comparator.comparingDouble(ModelAnimation::weight)).map(ModelAnimation::name).orElse("no clip");
    }
    /** Whether a fit made without knots can be replaced now. */
    private boolean fitAgain(SharedFit fit) {
        return (fit.withoutKnots || fit.shutOff) && (model==null || knotFitPossible(fit.definition) && fitBudgetLeft());
    }
    /** The budget is the tick thread's; what other threads do costs it nothing. */
    private void spend(long started){if(model!=null)spendFit(System.nanoTime()-started);}
    /**
     * Bytes of bone curves one model may send per second; 0 removes the limit. Motion that
     * needs a new accurate curve every tick or two (fast, detailed flapping) costs tens of
     * kilobytes a second per model. Past this rate the model is sent a longer curve through
     * the true poses at its ends and two points between: smooth and on time, but without the
     * detail a curve that long cannot hold. See {@link ca.atlasengine.multipart.GpuSettings#setModelBytesPerSecond}.
     */
    private RuntimePoseWindow rateLimited(RuntimePoseDefinition definition,RuntimePoseWindow window,int maximumTicks) {
        double limit=ca.atlasengine.multipart.GpuSettings.getModelBytesPerSecond();
        if(limit<=0 || window!=null && window.hasExpressions())return window;
        if(window!=null && encodedLength(window,definition)*20.0/window.duration()<=limit)return window;
        RuntimePoseWindow longest=null;
        for(int ticks=window==null?2:window.duration()+1;ticks<=maximumTicks;ticks++) {
            RuntimePoseWindow coarse;
            try {
                coarse=RuntimePoseWindow.sample(definition.bones(),0,ticks,this::sample);
            } catch(UnboundedSampling exactProgram) {
                return window; // Exact expressions are sent as programs, which are small.
            } catch(UnsupportedOperationException unencodable) {
                continue;
            }
            int bytes=encodedLength(coarse,definition);
            if(bytes==Integer.MAX_VALUE)continue;
            // Without a multi-tick curve the model would send a window like this one every tick.
            if(window==null && longest==null && bytes*20.0<=limit)return null;
            longest=coarse;
            if(bytes*20.0/ticks<=limit)return coarse;
        }
        return longest==null?window:longest;
    }
    void forget(){dropFollowing();currentFit=null;}
    private SharedFit markedFit;
    private double markedShift;
    /** Between two ticks: remembers which curve the model plays, for a tick that is worked out and then not used. */
    void mark(){markedFit=currentFit;markedShift=currentShift;}
    void backToMark(){dropFollowing();currentFit=markedFit;currentShift=markedShift;markedFit=null;}
    /** The fit behind the window the last {@link #fitAhead} returned. */
    private SharedFit currentFit;
    /** The {@link #shift} {@link #currentFit} was fitted at: where its window starts. */
    private double currentShift;
    /** Look-ahead requests: without a shareable key, served from the crowd cache, missed, refused for budget. */
    private static final java.util.concurrent.atomic.LongAdder[] FIT_COUNTERS={new java.util.concurrent.atomic.LongAdder(),
            new java.util.concurrent.atomic.LongAdder(),new java.util.concurrent.atomic.LongAdder(),new java.util.concurrent.atomic.LongAdder()};
    static long[] fitCounters(){return new long[]{FIT_COUNTERS[0].sumThenReset(),FIT_COUNTERS[1].sumThenReset(),FIT_COUNTERS[2].sumThenReset(),FIT_COUNTERS[3].sumThenReset()};}
    /** Closed, validated repeating bone cycle detected from {@link SharedFit#successor}. */
    record PeriodicCycle(List<RuntimePoseWindow> windows,PoseSnapshot[] expected,int period) {}
    /**
     * If the fit just returned by {@link #fitAhead} lies on a closed successor cycle fitting in
     * at most {@code maxSlots} slots, returns all windows and poses of one full cycle.
     */
    PeriodicCycle periodicCycle(RuntimePoseDefinition definition,int maxSlots) {
        var start=currentFit;
        if(start==null || start.window==null || start.definition!=definition || start.withoutKnots || maxSlots<1)return null;
        for(var animation:playing())
            if(animation.getClass()!=ca.atlasengine.multipart.animations.ModelAnimationClassic.class || animation.blendRate()!=0)return null;
        var windows=new ArrayList<RuntimePoseWindow>(Math.min(maxSlots,8));
        var fits=new ArrayList<SharedFit>(Math.min(maxSlots,8));
        var root=state().root();
        int period=0;
        var cur=start;
        for(int step=0;step<maxSlots;step++) {
            if(cur==null || cur.window==null || cur.definition!=definition || cur.scale!=start.scale || cur.withoutKnots)return null;
            var poses=cur.poses;
            int dur=cur.window.duration();
            if(poses==null || poses.length!=dur+1)return null;
            windows.add(cur.window.withRoot(root));
            fits.add(cur);
            period+=dur;
            if(period>16383)return null;
            var next=cur.successor;
            if(next==start) {
                var expected=new PoseSnapshot[period+1];
                expected[0]=fits.getFirst().poses[0];
                int at=1;
                for(var fit:fits) {
                    int d=fit.window.duration();
                    System.arraycopy(fit.poses,1,expected,at,d);
                    at+=d;
                }
                return new PeriodicCycle(List.copyOf(windows),expected,period);
            }
            cur=next;
        }
        return null;
    }
    /**
     * The local poses the window returned by the last {@link #fitAhead} passes through, one per
     * tick. Capturing a rig is a large part of a tick and a snapshot of a detailed rig is large,
     * so a crowd in one phase shares one set, exactly as it shares the window. The root of a
     * returned pose is not this model's: use {@link PoseSnapshot#withRoot}.
     */
    PoseSnapshot[] aheadPoses(int duration) {
        var fit=currentFit;
        var known=fit==null || fit.ticks()!=duration?null:fit.poses;
        if(known!=null && known.length==duration+1)return known;
        long started=System.nanoTime();
        var poses=new PoseSnapshot[duration+1];
        for(int tick=0;tick<=duration;tick++)poses[tick]=sample(tick);
        spend(started);
        if(fit!=null && fit.ticks()==duration)fit.poses=poses;
        return poses;
    }
    /**
     * Sampling, boundaries and fit keys are taken this many ticks later while positive: the
     * window after the one {@link #fitAhead} returned is fitted exactly as {@link #fitAhead}
     * would fit it once that one had played, and is shared with the crowd the same way.
     */
    private double shift;
    /** The fit to return to if the following windows are not published after all. */
    private SharedFit beforeFollowing;
    private double beforeFollowingShift;
    /** The fits behind the windows {@link #fitFollowing} returned since the last keep or drop. */
    private final List<SharedFit> followingFits=new ArrayList<>(3);
    private final List<Double> followingShifts=new ArrayList<>(3);
    /**
     * The window that starts where the one {@link #fitAhead} or this method last returned ends,
     * {@code offset} ticks from now, or null when there is none to publish yet (no multi-tick
     * curve, a program, or no fit budget this tick). Called again, it returns the window after
     * that one. Call {@link #keepFollowing} or {@link #dropFollowing} after.
     */
    RuntimePoseWindow fitFollowing(RuntimePoseDefinition definition,int offset,int maximumTicks) {
        if(offset<1)throw new IllegalArgumentException("Invalid following offset");
        var before=currentFit;double beforeShift=currentShift;
        // Only a window fitAhead returned has a fit to continue from; a one-tick fit does not.
        if(before==null || before.window==null || before.window.duration()+beforeShift!=offset)return null;
        shift=offset;
        try {
            var window=fitAhead(definition,maximumTicks,true);
            if(window==null){currentFit=before;currentShift=beforeShift;return null;}
            if(followingFits.isEmpty()){beforeFollowing=before;beforeFollowingShift=beforeShift;}
            followingFits.add(currentFit);followingShifts.add(currentShift);
            return window;
        } catch(UnsupportedOperationException none) {
            currentFit=before;currentShift=beforeShift;return null;
        } finally {shift=0;}
    }
    /** The poses the following window passes through, one per tick from its start. */
    PoseSnapshot[] followingPoses(int offset,int duration) {
        shift=offset;
        try {return aheadPoses(duration);} finally {shift=0;}
    }
    /**
     * Only the first {@code count} following windows were published: what follows the last of
     * them is fitted next, and the rest are forgotten.
     */
    void keepFollowing(int count) {
        if(count<0 || count>followingFits.size())throw new IllegalArgumentException("Kept following windows");
        if(count==0 && beforeFollowing!=null){currentFit=beforeFollowing;currentShift=beforeFollowingShift;}
        else if(count>0){currentFit=followingFits.get(count-1);currentShift=followingShifts.get(count-1);}
        followingFits.clear();followingShifts.clear();beforeFollowing=null;
    }
    /** The following windows were not published: what follows the published one is fitted again. */
    void dropFollowing(){keepFollowing(0);}
    /** A rig whose fastest knot fit is slower than this is not fitted on the tick thread. */
    private static final long KNOT_FIT_LIMIT_NANOS=10_000_000;
    /**
     * What a model's knot fits take, judged by the fastest: a cold JIT, a GC pause or a busy machine
     * only make a fit slower. The first one is nearly always cold, so a rig is not shut off before
     * two more were too slow as well, and then only for a while: bad luck must not last until the
     * server restarts.
     */
    static final class KnotCost {
        static final long SPACING_NANOS=1_000_000_000L,RETRY_NANOS=60_000_000_000L;
        private static final int SAMPLES=3;
        private int fits;private long fastest=Long.MAX_VALUE,started;
        KnotCost(long now){started=now-SPACING_NANOS;}
        boolean affordable(){return fastest<=KNOT_FIT_LIMIT_NANOS;}
        boolean shutOff(){return !affordable() && fits>=SAMPLES;}
        /** Whether a rig not known to be affordable may be measured now. */
        boolean measurable(long now){return now-started>=(shutOff()?RETRY_NANOS:SPACING_NANOS);}
        void begin(long now){started=now;}
        void end(long nanos){fits++;fastest=Math.min(fastest,nanos);}
    }
    private static final Map<String,KnotCost> KNOT_COST=new HashMap<>();
    /** Test hook: what this model's knot fits are taken to cost. */
    static synchronized void knotCost(String model,KnotCost cost){KNOT_COST.put(model,cost);}
    private static long knotWindowStart,knotWindowSpent,startsSpent;
    private static long budgetTick=Long.MIN_VALUE;
    /** The world whose ticks the budget is counted by; every world ticks once per server tick. */
    private static java.lang.ref.WeakReference<Object> budgetWorld=new java.lang.ref.WeakReference<>(null);
    private static final long BUDGET_WORLD_LOST_NANOS=250_000_000;
    /**
     * Reset the per-tick curve-fit budget once per server tick, never mid-tick on a slow tick.
     * Each world counts its own ticks, so only one of them resets the budget all worlds share;
     * another takes over when that one has no models updating any more.
     */
    static synchronized void beginTickBudget(Object world,long tick) {
        long now=System.nanoTime();
        if(budgetWorld.refersTo(world)){if(tick==budgetTick)return;}
        else if(budgetTick!=Long.MIN_VALUE && now-knotWindowStart<BUDGET_WORLD_LOST_NANOS)return;
        else budgetWorld=new java.lang.ref.WeakReference<>(world);
        budgetTick=tick;knotWindowSpent=startsSpent=0;knotWindowStart=now;
    }
    static synchronized long spentThisTick(){return knotWindowSpent;}
    private static void refreshBudgetWindow(long now) {
        if(budgetTick==Long.MIN_VALUE && now-knotWindowStart>=45_000_000L){knotWindowStart=now;knotWindowSpent=startsSpent=0;}
    }
    /**
     * Knot fits sample and validate the whole rig many times: milliseconds for a small rig, a
     * whole tick for a large one. They run on the tick thread, so they are rationed. A tick
     * spends a fixed budget on them across all models; a model without budget sends that tick
     * as a cubic or as observed poses and asks again on the next. A rig that is too slow for a
     * tick at all is tried once a minute, see {@link KnotCost}.
     */
    static synchronized boolean beginKnotFit(RuntimePoseDefinition definition) {
        long now=System.nanoTime();
        refreshBudgetWindow(now);
        if(fitsDenied)return false;
        if(unlimitedFits())return true;
        var cost=KNOT_COST.computeIfAbsent(definition.modelId(),id->new KnotCost(now));
        if(!knotFitAllowed(cost,now))return false;
        cost.begin(now);
        return true;
    }
    private static boolean knotFitAllowed(KnotCost cost,long now) {
        return cost.affordable()?knotWindowSpent<fitBudgetNanos()/2:cost.measurable(now);
    }
    /** Whether {@link #beginKnotFit} would currently succeed, without starting one. */
    static synchronized boolean knotFitPossible(RuntimePoseDefinition definition) {
        if(fitsDenied)return false;
        if(unlimitedFits())return true;
        long now=System.nanoTime();
        var cost=KNOT_COST.get(definition.modelId());
        return cost==null || knotFitAllowed(cost,now);
    }
    static synchronized void endKnotFit(RuntimePoseDefinition definition,long nanos) {
        var cost=KNOT_COST.get(definition.modelId());
        if(cost!=null)cost.end(nanos);
    }
    /**
     * Curve fitting of every kind allowed per server tick, across all models:
     * {@link ca.atlasengine.multipart.GpuSettings#getFitBudgetMicros}, of which knot fits may use half. The budget is wall-clock time, so tests run without it to stay deterministic and
     * exercise it through {@link #denyFits}.
     */
    private static long fitBudgetNanos(){return ca.atlasengine.multipart.GpuSettings.getFitBudgetMicros()*1000;}
    private static boolean unlimitedFits(){return ca.atlasengine.multipart.GpuSettings.getFitBudgetMicros()<=0;}
    private static volatile boolean fitsDenied;
    /** Test hook: refuse (or allow again) all curve fitting, as an exhausted budget would. */
    static synchronized void denyFits(boolean denied){fitsDenied=denied;}
    /**
     * True while this tick may still fit curves. When many models need a new curve in the same
     * tick (a player joins a crowd, a crowd changes animation together), the first ones are
     * fitted and the rest send this tick as observed poses and ask again on the next, so the
     * cost is spread over a few ticks instead of stalling one.
     */
    static synchronized boolean fitBudgetLeft() {
        long now=System.nanoTime();
        refreshBudgetWindow(now);
        return !fitsDenied && (unlimitedFits() || knotWindowSpent<fitBudgetNanos());
    }
    static synchronized void spendFit(long nanos){knotWindowSpent+=nanos;}
    /**
     * True while this tick may still start streams for models that got their first viewer. Starts
     * have as much time again as fits, not a share of it: a crowd that needs its whole fit budget
     * every tick must not keep a model from ever appearing.
     */
    static synchronized boolean startBudgetLeft() {
        refreshBudgetWindow(System.nanoTime());return unlimitedFits() || startsSpent<fitBudgetNanos();
    }
    static synchronized void spendStart(long nanos){startsSpent+=nanos;}
    /** True while this rig's knot fits are shut off because they are too slow for the tick thread. */
    static synchronized boolean knotsTooCostly(RuntimePoseDefinition definition) {
        var cost=KNOT_COST.get(definition.modelId());
        return !unlimitedFits() && cost!=null && cost.shutOff();
    }
    // ---- Fits on other threads ----
    /** The animations that shape this pose, and in a frozen copy the one that owns each channel. */
    private List<ModelAnimation> frozenAnimations;
    private Map<BoneAnimation,ModelAnimation> frozenOwners;
    private State frozenState;
    private List<ModelAnimation> playing(){return model==null?frozenAnimations:animations.renderAnimations();}
    private RuntimePosePredictor(List<PoseSource> bones,PoseSnapshot.Rig rig,List<ModelAnimation> playing,Map<BoneAnimation,ModelAnimation> owners,State state) {
        model=null;animations=null;names=List.of();
        this.bones=bones;this.rig=rig;frozenAnimations=playing;frozenOwners=owners;frozenState=state;
    }
    /**
     * The motion as it is now. Nothing changes the copy and it reads nothing of the model, so one
     * other thread may fit its curves. Null when a part of the motion cannot be copied.
     */
    private RuntimePosePredictor frozen() {
        refreshBones();
        var copies=new IdentityHashMap<ModelAnimation,ModelAnimation>();var owners=new IdentityHashMap<BoneAnimation,ModelAnimation>();
        var frozenBones=new ArrayList<PoseSource>(bones.size());
        for(var bone:bones) {
            var pose=((ModelBoneImpl)bone).frozenPose(channel->{
                var copy=channel.frozen();
                if(copy==null || !(animations.animationForChannel(channel) instanceof ModelAnimationClassic owner))return null;
                owners.put(copy,copies.computeIfAbsent(owner,o->owner.frozen()));return copy;
            });
            if(pose==null)return null;
            frozenBones.add(pose);
        }
        var playing=new ArrayList<ModelAnimation>();
        for(var animation:playing()) {
            if(animation.getClass()!=ModelAnimationClassic.class)return null;
            playing.add(copies.computeIfAbsent(animation,o->((ModelAnimationClassic)o).frozen()));
        }
        return new RuntimePosePredictor(frozenBones,rig,playing,owners,state());
    }
    /** One fit for a worker. One that is late is worth doing all the same: a clip comes back to this phase, in this model or another. */
    private record Request(SharedKey key,RuntimePosePredictor motion,RuntimePoseDefinition definition,int maximumTicks,SharedFit source,long due,
                           java.util.concurrent.atomic.AtomicInteger asked) implements Runnable {
        @Override public void run() {
            try {
                motion.beginSampling();
                var window=motion.fitAhead(definition,maximumTicks,false);
                if(source!=null)source.successor=motion.currentFit;
                if(window==null)window=motion.fitPreferred(definition).window();
                motion.aheadPoses(window.duration());window.modelRadiusBound();
            } catch(UnsupportedOperationException noCurve) {
                // The model sends this motion as observed poses.
            } catch(Throwable failure) {
                if(FAILED.add(definition.modelId()))
                    LOGGER.log(System.Logger.Level.WARNING,"Model '"+definition.modelId()+"': fitting a curve failed; its poses are sent tick by tick instead",failure);
            } finally {
                if(source!=null)source.asked=false;
                REQUESTED.remove(key);
            }
        }
        /** What is still in time goes first, the soonest needed first; then what was asked for most. */
        private boolean before(Request other,long now) {
            boolean inTime=due-now>0;
            if(inTime!=(other.due-now>0))return inTime;
            return inTime?due-other.due<0:asked.get()>other.asked.get();
        }
    }
    /** A worker's turn: every request comes with one, and it takes whatever matters most by then. */
    private static void fitMostWanted() {
        Request best=null;
        synchronized(WAITING) {
            long now=System.nanoTime();
            for(var request:WAITING.values())if(request.asked.get()>=0 && (best==null || request.before(best,now)))best=request;
            if(best==null)return;
            best.asked.set(Integer.MIN_VALUE); // Taken.
        }
        best.run();
    }
    private static final System.Logger LOGGER=System.getLogger(RuntimePosePredictor.class.getName());
    private static final Set<String> FAILED=java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** What a worker has or will have in hand, so that a crowd in one phase asks once. */
    private static final Map<SharedKey,Request> WAITING=new java.util.concurrent.ConcurrentHashMap<>();
    private static final Set<SharedKey> REQUESTED=WAITING.keySet();
    /** Not a setting: 0 fits on the tick thread only; two threads are enough for hundreds of models. */
    private static final int FIT_THREADS=ca.atlasengine.multipart.ConfigProblem.whole("wsee.gpu.fitThreads",0,0);
    private static final int MAX_REQUESTED=512;
    private static final java.util.concurrent.Executor POOL=FIT_THREADS<=0?null:pool();
    private static volatile java.util.concurrent.Executor workers=POOL;
    private static java.util.concurrent.Executor pool() {
        var pool=new java.util.concurrent.ThreadPoolExecutor(FIT_THREADS,FIT_THREADS,10,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.LinkedBlockingQueue<>(),
                Thread.ofPlatform().daemon().name("wsee-fit-",0).factory());
        pool.allowCoreThreadTimeOut(true);return pool;
    }
    /** Test hook: who runs the fits, however late; null for the tick thread only. */
    static void fitOn(java.util.concurrent.Executor executor){workers=executor;}
    private static final long TICK_NANOS=50_000_000;
    /**
     * Asks a worker for the curve that starts {@code offset} ticks from now. The result only goes
     * into the caches, under the exact motion, phase and pose it was made for. So it does not
     * matter when it is ready: a model that reaches that state later finds it, and one that was
     * faster or was interrupted has sent observed poses, as without a fit budget.
     */
    void requestAhead(RuntimePoseDefinition definition,int offset,int maximumTicks) {
        var executor=workers;
        if(executor==null || unlimitedFits() && !fitsDenied || !definition.nativeExpressions().isEmpty())return;
        var source=currentFit!=null && currentFit.window!=null && currentShift+currentFit.window.duration()==offset?currentFit:null;
        if(source!=null && (source.asked || source.successor!=null))return;
        shift=offset;
        try {
            var motion=fitKey(List.of(),0,-maximumTicks);if(motion==null)return;
            var pose=sample(0).localCacheKey();double scale=Math.abs(state().root().scale());
            var key=new SharedKey(definition,motion,pose,scale);
            var known=SHARED_AHEAD.get(key);
            if(known!=null && !known.withoutKnots && (known.window!=null || SHARED_PREFERRED.containsKey(new SharedKey(definition,fitKey(List.of(),0,1),pose,scale)))) {
                if(source!=null)source.successor=known;
                return;
            }
            var waiting=WAITING.get(key);
            if(waiting!=null){waiting.asked.updateAndGet(times->times<0?times:times+1);return;}
            if(source==null && WAITING.size()>=MAX_REQUESTED)return;
            var frozen=frozen();
            if(frozen==null)return;
            frozen.shift=offset;
            var request=new Request(key,frozen,definition,maximumTicks,source,System.nanoTime()+offset*TICK_NANOS,new java.util.concurrent.atomic.AtomicInteger());
            if(WAITING.putIfAbsent(key,request)!=null)return;
            if(source!=null)source.asked=true;
            executor.execute(executor==POOL?RuntimePosePredictor::fitMostWanted:request);
        } catch(UnsupportedOperationException unpredictable) {
            // Nothing to fit ahead of time.
        } finally {shift=0;}
    }

    /** Set when the last look-ahead fit skipped knots for lack of budget: its result is not cached. */
    private boolean knotsDeferred;
    /** The last look-ahead fit would have been better with more time, so {@link CurveFile} does not get it. */
    private boolean cutShort;
    /** It went without knots because the model's are shut off, which can end. */
    private boolean shutOff;
    private record SharedKey(RuntimePoseDefinition definition,FitKey motion,Object pose,double scale) {
        @Override public boolean equals(Object other) {
            return other instanceof SharedKey key && definition==key.definition && scale==key.scale && motion.equals(key.motion) && pose.equals(key.pose);
        }
        @Override public int hashCode(){return 31*(31*System.identityHashCode(definition)+motion.hashCode())+Double.hashCode(scale);}
    }
    /** One fitted window, shared by every model that reaches the same state. */
    private static final class SharedFit {
        final RuntimePoseDefinition definition;final RuntimePoseWindow window;final boolean withoutKnots;final double scale;
        /** The local poses the window passes through, one per tick; filled by the first model to need them. */
        volatile PoseSnapshot[] poses;
        /** The fit that follows when this window is played to its end undisturbed. */
        volatile SharedFit successor;
        /** A worker has been asked for {@link #successor}. */
        volatile boolean asked;
        /** Made while the model's knots were shut off: good enough to loop, and fitted again when they are tried again. */
        volatile boolean shutOff;
        /** Of two fits of the same motion, the one to keep. */
        static SharedFit better(SharedFit old,SharedFit made){return old.withoutKnots || old.shutOff?made:old;}
        /** Without a longer curve the model is sent one for the next tick alone, see {@link #fitPreferred}. */
        int ticks(){return window==null?1:window.duration();}
        SharedFit(RuntimePoseDefinition definition,RuntimePoseWindow window,boolean withoutKnots,double scale) {
            this.definition=definition;this.window=window;this.withoutKnots=withoutKnots;this.scale=scale;
        }
    }
    private static final Map<SharedKey,SharedFit> SHARED_AHEAD=Collections.synchronizedMap(
            new LinkedHashMap<>(256,.75f,true) {
                @Override protected boolean removeEldestEntry(Map.Entry<SharedKey,SharedFit> eldest){return size()>GpuSettings.getCurveCacheSize();}
            });
    /** Bytes a curve may take: a dense slot, unless the whole ring still works with full-size ones. */
    static int slotCapacity(RuntimePoseDefinition definition) {
        int history=definition.nativeBandBytes()-NativePoseStream.ROOT_TRACK_BYTES;
        return history/RuntimePoseTransport.SLOT_BYTES<5?definition.nativeDenseSlotBytes()-NativePoseStream.BOUND_BYTES:RuntimePoseTransport.SLOT_BYTES;
    }
    private static int encodedLength(RuntimePoseWindow window,RuntimePoseDefinition definition) {
        return window.encodedLength(definition.palette(),slotCapacity(definition));
    }
    private static boolean fits(RuntimePoseWindow window,RuntimePoseDefinition definition) {
        return encodedLength(window,definition)!=Integer.MAX_VALUE;
    }
    /** The longest cubic of up to {@code maximumTicks}, simplified if it needs to be, or null when it is one tick or does not fit. */
    private RuntimePoseWindow encodable(RuntimePoseWindow.Fit fitted,RuntimePoseDefinition definition) {
        if(fitted.window().duration()==1)return null;
        if(fits(fitted.window(),definition))return fitted.window();
        var simple=fitted.window().simplifyForCapacity(this::sample,definition.palette(),slotCapacity(definition));
        return simple==null?null:simple.window();
    }
    private RuntimePoseWindow fitSampledExpressionAhead(RuntimePoseDefinition definition,int maximumTicks) {
        double boundary=nextBoundary(0);
        int limit=boundary>=1 && boundary<maximumTicks?(int)Math.floor(boundary):maximumTicks;
        if(limit<2)return null;
        try {return encodable(RuntimePoseWindow.fit(definition.bones(),0,limit,this::sample),definition);}
        catch(UnsupportedOperationException noCubic){return null;}
    }
    private RuntimePoseWindow fitAheadUncached(RuntimePoseDefinition definition,int maximumTicks) {
        RuntimePoseWindow cubic=null;
        try {cubic=encodable(fit(definition.bones(),0,0,maximumTicks),definition);}
        catch(UnboundedSampling exactProgram) {
            var program=fitProgramAhead(definition);
            // Packs whose shaders do not grow with the model have no programs; a validated cubic
            // over sampled poses still beats observed ticks.
            return program==null && definition.nativeSampledExpressions() && definition.nativeExpressions().isEmpty()
                    ?fitSampledExpressionAhead(definition,maximumTicks):program;
        } catch(UnsupportedOperationException noMultiTickCubic) {
            // Corners or fast motion inside the first tick: only knots can span them.
        }
        // Knots only help where a keyframe corner ended the cubic. Without a corner in reach the
        // cubic is as long as its accuracy allows, and fitting knots would only cost server time.
        // A knot fit samples and validates the whole rig many times, far more work than a cubic,
        // so it is only attempted when corners leave the cubic shorter than three ticks.
        if(cubic!=null && cubic.duration()>=3 || !(nextBoundary(0)<maximumTicks))return cubic;
        if(model!=null && !beginKnotFit(definition)){shutOff=knotsTooCostly(definition);knotsDeferred=!shutOff;cutShort=true;return cubic;}
        long started=System.nanoTime();
        RuntimePoseWindow knots;
        try {knots=fitPiecewiseAhead(definition,maximumTicks,cubic==null?1:cubic.duration());}
        finally {if(model!=null)endKnotFit(definition,System.nanoTime()-started);}
        if(cubic==null || knots==null)return cubic==null?knots:cubic;
        // Both are valid: keep whichever costs fewer bytes per tick of motion.
        double cubicCost=encodedLength(cubic,definition)/(double)cubic.duration();
        double knotCost=encodedLength(knots,definition)/(double)knots.duration();
        return knotCost<cubicCost?knots:cubic;
    }
    /**
     * Keyframe corners less than {@code span} ticks after {@code from}, as fractions of that span.
     * Each comes with a moment just before and just after it: even an authored step can be
     * smaller than the spatial budget, so both sides are checked against the actual curve.
     */
    private List<Double> corners(double from,double span) {
        var corners=new ArrayList<Double>();double cursor=from;
        for(int count=0;;count++) {
            double boundary=nextBoundary(cursor);
            if(boundary>=from+span)return corners;
            if(boundary<=cursor || count==4095)throw new UnsupportedOperationException("Unusable animation boundaries");
            double at=(boundary-from)/span,epsilon=Math.min(1e-7,Math.min(at,1-at)/4);
            corners.add(at-epsilon);corners.add(at);corners.add(at+epsilon);cursor=boundary;
        }
    }
    /** Knots for continuous corners, or discrete steps where the source jumps. */
    private static RuntimePoseWindow.Fit fitKnots(RuntimePoseDefinition definition,java.util.function.DoubleFunction<PoseSnapshot> source,List<Double> corners,long deadline,java.util.function.Predicate<RuntimePoseWindow> usable) {
        try {return RuntimePoseWindow.fitPiecewise(definition.bones(),source,corners,deadline,usable);}
        catch(UnsupportedOperationException unsupported) {
            if(deadline!=0 && System.nanoTime()>deadline)throw unsupported;
            var stepped=RuntimePoseWindow.fitStepped(definition.bones(),source,corners);
            if(stepped==null)throw unsupported;
            return stepped;
        }
    }
    /** One piecewise window across the keyframe corners of the next several ticks. */
    private RuntimePoseWindow fitPiecewiseAhead(RuntimePoseDefinition definition,int maximumTicks,int longerThan) {
        // Halve the span on failure: each attempt samples and validates the whole rig.
        long deadline=model==null || unlimitedFits()?0:System.nanoTime()+KNOT_FIT_LIMIT_NANOS;
        for(int ticks=maximumTicks;ticks>longerThan;ticks/=2) {
            final int span=ticks;
            // The fitter works in fractions of the window; stretch the source to match.
            java.util.function.DoubleFunction<PoseSnapshot> source=fraction->sample(fraction*span);
            try {
                var window=fitKnots(definition,source,corners(0,span),deadline,curve->fits(curve,definition)).window();
                // Clock jitter is validated on the unstretched window, where it is largest.
                var stepped=window.validatedClockSteps(source);
                window=(stepped==null?window:stepped.window()).stretched(span);
                if(fits(window,definition))return window;
            } catch(UnsupportedOperationException tooComplexForThisSpan) {
                // Try a shorter span: fewer corners and less motion per window.
            }
            // A rig that cannot finish its longest span in time is not worth shorter attempts.
            if(deadline!=0 && System.nanoTime()>deadline){cutShort=true;return null;}
        }
        return null;
    }
    /** Exact expressions run as programs in the shader, which can span up to 120 ticks (6 s) in one slot. */
    private RuntimePoseWindow fitProgramAhead(RuntimePoseDefinition definition) {
        for(int duration:new int[]{RuntimePoseWindow.MAX_EXPRESSION_TICKS,64,32,16,8,6,4,3,2}) {
            RuntimePoseWindow candidate;
            try {candidate=expressionCandidate(definition,duration);}
            catch(UnsupportedOperationException outsideProtocol){continue;}
            if(candidate==null || !fits(candidate,definition))continue;
            var fit=candidate.validated(this::sample);
            if(fit!=null)return fit.window();
        }
        return null;
    }
    private RuntimePoseWindow expressionCandidate(RuntimePoseDefinition definition,int duration) {
        var catalog=definition.nativeExpressions();
        if(catalog.isEmpty())return null;
        for(var animation:playing())
            if(animation.getClass()!=ca.atlasengine.multipart.animations.ModelAnimationClassic.class || animation.blendRate()!=0)return null;
        if(nextBoundary(0)<duration)return null;
        refreshBones();var compiled=new HashMap<String,ca.atlasengine.multipart.mql.ShaderExpression[]>();
        // Only the live bones have programs; motion is not frozen for a pack that uses them.
        var bones=this.bones.stream().map(ModelBoneImpl.class::cast).toList();
        for(var bone:bones)compiled.put(bone.getName(),bone.shaderLocalPose(shift));
        var candidate=RuntimePoseWindow.expressionCandidate(definition.bones(),this::sample,compiled,catalog,duration);
        for(var bone:bones) {
            int required=bone.exactExpressionChannels();var channels=compiled.get(bone.getName());
            for(int c=0;c<9;c++)if((required&(1<<c))!=0) {
                if(channels==null || channels[c]==null)return null;
                if(channels[c].source()!=null && (candidate==null || !candidate.hasExpression(bone.getName(),c)))return null;
            }
        }
        return candidate;
    }
    /** Enough for a short loop; snapshots of a detailed rig are large. */
    private static final int CACHED_PHASES=24;
    private final LinkedHashMap<Motion,PoseSnapshot> samples=new LinkedHashMap<>(16,.75f,true);
    private State sampledState;
    /** Poses and motion keys by how far ahead they are, while nothing animates in between. */
    private Map<Double,PoseSnapshot> samplingBatch;
    private final Map<Double,Motion> motionBatch=new HashMap<>();
    void beginSampling(){samplingBatch=new HashMap<>();motionBatch.clear();}
    void endSampling(){samplingBatch=null;motionBatch.clear();}
    public PoseSnapshot sample(double ticksAhead) {
        double at=ticksAhead+shift;
        if(samplingBatch!=null) {
            var cached=samplingBatch.get(at);if(cached!=null)return cached;
            var pose=sampleUncached(at);samplingBatch.put(at,pose);return pose;
        }
        return sampleUncached(at);
    }
    private PoseSnapshot sampleUncached(double ticksAhead) {
        refreshBones();var current=state();
        // The clock of an endless expression keeps growing, so the same phase comes out a rounding
        // error apart. Keep the pose it had before: only an equal pose finds the curve made for it.
        if(!sameLocalState(current,sampledState))samples.clear();sampledState=current;
        var motion=ticksAhead==0?motionAt(0):null;
        var known=motion==null?null:samples.get(motion);if(known!=null)return known.withRoot(current.root());
        var pose=capture(current.root(),ticksAhead,channel -> weight(channel,ticksAhead));
        if(motion!=null){samples.put(motion,pose);while(samples.size()>CACHED_PHASES)samples.pollFirstEntry();}
        return pose;
    }
    private PoseSnapshot capture(PoseSnapshot.Root root,double ticksAhead,java.util.function.ToDoubleFunction<BoneAnimation> weights) {
        var locals=new ModelBoneImpl.LocalPose[bones.size()];
        for(int i=0;i<locals.length;i++)locals[i]=bones.get(i).sampleLocalPose(ticksAhead,weights);
        return PoseSnapshot.compose(rig,locals,root);
    }

    private record PreferredKey(RuntimePoseDefinition definition,FitKey motion) {
        @Override public boolean equals(Object other){return other instanceof PreferredKey key && definition==key.definition && motion.equals(key.motion);}
        @Override public int hashCode(){return 31*System.identityHashCode(definition)+motion.hashCode();}
    }
    private record PreferredEntry(RuntimePoseWindow.Fit fit, RuntimePoseWindow.Error baseError) {}
    private static final Map<SharedKey, PreferredEntry> SHARED_PREFERRED = Collections.synchronizedMap(
            new LinkedHashMap<>(256, .75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<SharedKey, PreferredEntry> eldest) { return size() > GpuSettings.getCurveCacheSize(); }
            });
    private final LinkedHashMap<PreferredKey, PreferredEntry> preferred = new LinkedHashMap<>(16, .75f, true);
    private State preferredState;
    /** Compare encoded candidates before spending spatial validation on an optional program. */
    RuntimePoseWindow.Fit fitPreferred(RuntimePoseDefinition definition) {
        refreshBones(); var current = state();
        if (!sameLocalState(current, preferredState)) preferred.clear(); preferredState = current;
        // The immutable definition identity already binds geometry/catalog/capabilities.
        // Do not hash every mesh probe again merely to look up a repeated animation phase.
        var motion = fitKey(List.of(), 0, 1); var key = motion == null ? null : new PreferredKey(definition, motion);
        var entry = key == null ? null : preferred.get(key);
        if (entry != null && RuntimePoseWindow.isUnit(current.root()) && RuntimePoseWindow.isUnit(entry.fit().window().root())) {
            var cached = entry.fit();
            double ratio = Math.abs(current.root().scale() / cached.window().root().scale());
            if (Double.isFinite(ratio) && entry.baseError().scaled(ratio).within(.5)
                    && cached.error().scaled(ratio).within(cached.window().clockStepBand() ? 7d / 8 : .5))
                return new RuntimePoseWindow.Fit(cached.window().withRoot(current.root()), cached.error().scaled(ratio));
        }
        // As with longer curves, another model in the same phase and pose has the same next tick.
        var shared = key == null || !RuntimePoseWindow.isUnit(current.root()) ? null
                : new SharedKey(definition, motion, sample(0).localCacheKey(), Math.abs(current.root().scale()));
        var known = shared == null ? null : SHARED_PREFERRED.get(shared);
        // Fitted in an earlier run of the server.
        var file = known == null && shared != null ? CurveFile.current() : null;
        var stored = file == null ? null : file.key(definition, 1, motion.motion().keys, sample(0), shared.scale());
        if (stored != null) {
            var curve = file.get(stored, definition, sample(0));
            if (curve != null) SHARED_PREFERRED.put(shared, known = curve.window() == null ? NO_SLOT : new PreferredEntry(new RuntimePoseWindow.Fit(curve.window(), curve.error()), curve.baseError()));
        }
        if (known == null) {
            // What is left is a one-tick knot fit per tick. For a rig where that is too slow, send
            // this tick as observed motion and try a cubic again from the next one.
            // Fitting is rationed per tick; without budget this tick is sent as observed.
            if(model!=null && (knotsTooCostly(definition) || !fitBudgetLeft()))throw new UnboundedSampling();
            long started=System.nanoTime();
            try {
                var result = fitPreferredUncached(definition);
                var baseError = result.error();
                var stepped = result.window().validatedClockSteps(this::sample);
                if (stepped != null) result = new RuntimePoseWindow.Fit(stepped.window(), stepped.error().worst(baseError));
                known = new PreferredEntry(result, baseError);
            } catch (TooDetailed noSlot) { known = NO_SLOT; }
            finally {spend(started);}
            if (shared != null) SHARED_PREFERRED.put(shared, known);
            if (stored != null) file.put(stored, known == NO_SLOT ? new CurveFile.Curve(null, null, null)
                    : new CurveFile.Curve(known.fit().window(), known.fit().error(), known.baseError()));
        }
        if (known == NO_SLOT) throw new TooDetailed();
        if (key != null) { preferred.put(key, known); while (preferred.size() > 32) preferred.pollFirstEntry(); }
        return new RuntimePoseWindow.Fit(known.fit().window().withRoot(current.root()), known.fit().error());
    }
    /** No curve of one tick is both accurate enough and small enough for a slot. */
    private static final class TooDetailed extends UnsupportedOperationException {
        TooDetailed(){super("Validated motion exceeds all native encoding capacities");}
    }
    private static final PreferredEntry NO_SLOT = new PreferredEntry(null, null);
    static final class UnboundedSampling extends UnsupportedOperationException {
        UnboundedSampling(){super("Procedural source needs an exact compiled expression or observed inputs");}
    }
    private RuntimePoseWindow.Fit fitPreferredUncached(RuntimePoseDefinition definition) {
        if(bones.stream().anyMatch(b->b.exactExpressionChannels()!=0)) {
            // A finite grid can alias high-frequency or nested functions. Never choose a
            // cheaper sampled approximation merely because those probes happened to agree.
            var program=expressionCandidate(definition,1);
            if(program!=null && fits(program,definition)) {
                var fit=program.validated(this::sample);if(fit!=null)return fit;
            }
            throw new UnboundedSampling();
        }
        RuntimePoseWindow.Fit sampled=null;
        try {sampled=fit(definition.bones(),0,0,1);}catch(UnsupportedOperationException onlyKnotsCan){}
        int sampledBytes=sampled==null?Integer.MAX_VALUE:encodedLength(sampled.window(),definition);
        try {
            var program=expressionCandidate(definition,1);
            if(program!=null && encodedLength(program,definition)<sampledBytes) {
                var validated=program.validated(this::sample);if(validated!=null)return validated;
            }
        }catch(UnsupportedOperationException unsupportedProgram){/* Samples remain valid. */}
        if(sampledBytes!=Integer.MAX_VALUE)return sampled;
        if(sampled!=null) {
            var compact=sampled.window().simplifyForCapacity(this::sample,definition.palette(),slotCapacity(definition));
            if(compact!=null)return compact;
        }
        var corners=corners(0,1);
        var segmented=fitKnots(definition,this::sample,corners,0,curve->true);
        if(fits(segmented.window(),definition))return segmented;
        var reduced=segmented.window().simplifyPiecewiseForCapacity(this::sample,corners,definition.palette(),slotCapacity(definition));
        if(reduced!=null)return reduced;
        throw new TooDetailed();
    }

    private static boolean sameLocalState(State a,State b) {
        // Standard cached samplers depend on skeletal inputs, not item appearance.
        // Keep renderState in State for publication invalidation, but a hit-color
        // change must not discard every validated phase of an unchanged animation.
        return b!=null && a.revision()==b.revision();
    }

    private double weight(BoneAnimation channel,double ticksAhead) {
        var animation=model==null?frozenOwners.get(channel):animations.animationForChannel(channel);
        if(animation==null)throw new UnsupportedOperationException("Channel has no registered blend predictor: "+channel.name());
        return animation.sampleWeight(ticksAhead);
    }

    /**
     * Whether a channel shapes the pose at any time from then on. A loop that waits without weight for a clip played once
     * does not: with it in the key, no two creatures in the same swing would share a curve, for their loops are never at the
     * same place; and its keyframes would cut the curve short.
     */
    private boolean heard(BoneAnimation channel,double ticksAhead) {
        if(channel.isLayer())return true;
        var animation=model==null?frozenOwners.get(channel):animations.animationForChannel(channel);
        return animation==null || animation.getClass()!=ca.atlasengine.multipart.animations.ModelAnimationClassic.class
                || animation.sampleWeight(ticksAhead)!=0 || animation.sampleWeight(1e9)!=0;
    }

    /** Strictly subsequent curve/loop/weight endpoint; API events may invalidate sooner. */
    public double nextBoundary(double ticksAhead) {
        return shift==0?boundaryAfter(ticksAhead):boundaryAfter(ticksAhead+shift)-shift;
    }
    private double boundaryAfter(double ticksAhead) {
        refreshBones();
        if(!Double.isFinite(ticksAhead)||ticksAhead<0)throw new IllegalArgumentException("Invalid prediction offset");
        double boundary=Double.POSITIVE_INFINITY;
        for(var bone:bones)boundary=Math.min(boundary,bone.nextLocalPoseBoundary(ticksAhead,channel->heard(channel,ticksAhead)));
        for(var animation:playing())boundary=Math.min(boundary,animation.nextWeightBoundary(ticksAhead));
        return boundary;
    }

    private State fittedState;
    private record FitKey(int maximumTicks,List<RuntimePoseWindow.Bone> rig,Motion motion) {
        /** Without the rig: that would read every point of the mesh. */
        @Override public int hashCode(){return 31*motion.hash+maximumTicks;}
    }
    /** What identifies the motion from some moment on; hashed once, as it is long. */
    private static final class Motion {
        final List<Object> keys;final int hash;
        Motion(List<Object> keys){this.keys=keys;hash=keys.hashCode();}
        @Override public int hashCode(){return hash;}
        @Override public boolean equals(Object other){return this==other || other instanceof Motion motion && hash==motion.hash && keys.equals(motion.keys);}
    }
    private final LinkedHashMap<FitKey,RuntimePoseWindow.Fit> fits=new LinkedHashMap<>(16,.75f,true);

    private static final ClassValue<Boolean> CACHEABLE_BONE=new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {return type.getMethod("sampleLocalPose",double.class,java.util.function.ToDoubleFunction.class).getDeclaringClass()==ModelBoneImpl.class;}
            catch(NoSuchMethodException impossible){throw new AssertionError(impossible);}
        }
    };
    private FitKey fitKey(List<RuntimePoseWindow.Bone> rig,double ahead,int duration) {
        var motion=motionAt(ahead+shift);
        return motion==null?null:new FitKey(duration,List.copyOf(rig),motion);
    }
    /** The motion from {@code ahead} ticks from now on, ignoring {@link #shift}; null when it cannot be shared. */
    private Motion motionAt(double ahead) {
        var motion=samplingBatch==null?null:motionBatch.get(ahead);
        if(motion==null) {
            motion=motion(ahead);if(motion!=null && samplingBatch!=null)motionBatch.put(ahead,motion);
        }
        return motion;
    }
    private Motion motion(double ahead) {
        var keys=new ArrayList<Object>();
        for(var animation:playing()) {
            if(animation.getClass()!=ca.atlasengine.multipart.animations.ModelAnimationClassic.class)return null;
            keys.add(animation.name());keys.add(animation.sampleWeight(ahead));keys.add(animation.blendRate());
        }
        for(var bone:bones) {
            if(model!=null && !CACHEABLE_BONE.get(bone.getClass()))return null;
            var key=bone.predictionCacheKey(ahead,channel->weight(channel,ahead),channel->heard(channel,ahead));
            if(key==null)return null;
            keys.add(key);
        }
        return new Motion(keys);
    }

    /** Fit integer windows; continuous fractional keyframes require explicit boundary validation. */
    public RuntimePoseWindow.Fit fit(List<RuntimePoseWindow.Bone> rig,long start,double ticksAhead,int maximumTicks) {
        if(maximumTicks<1||maximumTicks>RuntimePoseWindow.MAX_TICKS)throw new IllegalArgumentException("Invalid maximum span");
        refreshBones();
        if(bones.stream().anyMatch(b->b.exactExpressionChannels()!=0))throw new UnboundedSampling();
        var current=state();
        // Root affines and appearance do not change standard local channels. Skeletal
        // revisions still invalidate; custom channels remain outside the cache.
        if(!sameLocalState(current,fittedState))fits.clear();fittedState=current;
        // The exact motion key already identifies channel phases, direction, masks and weights.
        // A validated cached request includes its boundary decision; do not walk every channel
        // a second time to rediscover the same boundary on each loop repetition.
        var key=fitKey(rig,ticksAhead,maximumTicks);
        var cached=key==null?null:fits.get(key);
        if(cached!=null) {
            double oldScale=cached.window().root().scale(),newScale=current.root().scale();
            if(oldScale!=0 && newScale!=0 && RuntimePoseWindow.isUnit(cached.window().root()) && RuntimePoseWindow.isUnit(current.root())) {
                double ratio=Math.abs(newScale/oldScale);var error=cached.error().scaled(ratio);
                if(Double.isFinite(ratio) && error.within(.5))
                    return new RuntimePoseWindow.Fit(cached.window().withRoot(current.root()).atStart(start),error);
            }
        }
        double end=Math.min(ticksAhead+maximumTicks,nextBoundary(ticksAhead));
        double duration=end-ticksAhead;
        RuntimePoseWindow.Fit result;
        if(duration>=1) {
            // Stop at the last representable whole tick before the authored corner.
            result=RuntimePoseWindow.fit(rig,start,(int)Math.floor(duration),t -> sample(ticksAhead+t));
        } else {
            // A fractional corner can lie inside a server tick. It is safe to fit across
            // a continuous corner only after checking both limits and the actual corner,
            // in addition to the ordinary 320 Hz spatial probes. Small discontinuities
            // may fit the same hard error limits; large steps and narrow spikes must fail.
            var corners=corners(ticksAhead,1);
            result=RuntimePoseWindow.fit(rig,start,1,t -> sample(ticksAhead+t));
            var error=result.error();
            for(double at:corners)error=error.worst(RuntimePoseWindow.spatialError(rig,sample(ticksAhead+at),result.window().pose(at)));
            if(!error.within(.5))throw new UnsupportedOperationException("Fractional corner exceeds spatial error limits");
            result=new RuntimePoseWindow.Fit(result.window(),error);
        }
        if(key!=null){fits.put(key,result);while(fits.size()>32)fits.pollFirstEntry();}
        return result;
    }
}
