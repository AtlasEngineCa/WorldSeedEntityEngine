package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;

import java.util.*;

/**
 * Committed history addressed by native display interpolation, never by GameTime.
 *
 * <p>Bone curves live in a ring of slots. A slot starts with a header of
 * {@value NativePoseEncoder#HEADER_BYTES} bytes, then the motion ({@link NativePoseEncoder}), two
 * rest root frames, the carrier's Z origin and the bound of the model's radius. The root is a
 * track of its own behind the slots: a ring of per-tick keys, so curves carry no root and may be
 * published before they are played. Layout: tools/native_lookahead_shader.py.
 */
final class NativePoseStream {
    static final class HistoryPressure extends UnsupportedOperationException {
        HistoryPressure(){super("Native pose history awaits slow viewer acknowledgement");}
    }
    static final class DenseOverflow extends UnsupportedOperationException {
        DenseOverflow(){super("Native pose exceeds dense history slot; rebuilding legacy history");}
    }
    /**
     * The orbit clock is read relative to the newest window, so only the 21-bit window start
     * and generation fields bound it: about 29 hours of ticks.
     */
    static final int MAX_ORBIT_SEQUENCE=(1<<21)-64;
    private static final int MAX_GENERATION=(1<<21)-8;
    /** Most slots the shader looks through: full-size ones, and dense ones. */
    static final int SLOT_COUNT=8,DENSE_SLOT_COUNT=14;
    static final int DENSE_SLOT_BYTES=1152;
    static final Set<Integer> DENSE_SLOT_SIZES=Set.of(512,768,DENSE_SLOT_BYTES,1408);
    /** Digits of the model's radius at the end of a slot. */
    static final int BOUND_BYTES=3;

    // 46 keys * 26 bytes = 1196 bytes; 65 bytes for optional analytic root (1196..1260);
    // 12 bytes for optional periodic bone loop (1261..1272); 7 bytes for slot summary (1273..1279);
    // total 1280 bytes (10 map rows).
    static final int ROOT_KEYS=46,ROOT_KEY_STRIDE=26,ANALYTIC_ROOT_OFFSET=ROOT_KEYS*ROOT_KEY_STRIDE,
            ANALYTIC_ROOT_BYTES=65,BONE_LOOP_OFFSET=ANALYTIC_ROOT_OFFSET+ANALYTIC_ROOT_BYTES,
            BONE_LOOP_BYTES=12,SLOT_SUMMARY_OFFSET=BONE_LOOP_OFFSET+BONE_LOOP_BYTES,
            SLOT_SUMMARY_BYTES=7,ROOT_TRACK_BYTES=1280;
    private static final int BONE_LOOP_REF_STEP=400;
    /**
     * Root keys written ahead of the tick they belong to. The ring must also keep the keys the
     * delayed clock can still reach, so this plus the playback buffer stays below ROOT_KEYS.
     */
    static final int ROOT_AHEAD=34;
    /** Root keys written ahead that repeat this tick's root, when its motion cannot be continued. Without a key the shader draws nothing. */
    private static final int ROOT_HELD=5;
    /** Header digit holding a window's prefetch delay; slot zero's copy belongs to the map. */
    static final int PREFETCH_DELAY_DIGIT=27;
    /** The latest a prefetched curve may start after its commit: up to five full curves ahead. */
    static final int MAX_PREFETCH_DELAY=5*RuntimePoseWindow.MAX_TICKS;
    /** Curves published after the one about to play, in the same map change. */
    static final int MAX_FOLLOWING=5;
    /** A predicted key within these bounds of the real root is left as it is, for a viewer within {@link #ROOT_TOLERANCE_DISTANCE}. */
    private static final double ROOT_POSITION_TOLERANCE=.01,ROOT_ROTATION_TOLERANCE=4e-6;
    /**
     * Beyond this many blocks from its nearest viewer a model's root tolerance grows with the
     * distance, so it stays about the same size on screen. Steady motion such as walking a
     * circle or bobbing in flight drifts from a constant-acceleration prediction within a few
     * ticks, and every corrected key is a map change.
     */
    static final double ROOT_TOLERANCE_DISTANCE=32;
    /** Close to the camera the tolerance shrinks to this share: there a hundredth of a block is several pixels. */
    private static final double NEAREST_TOLERANCE=.25;

    /**
     * {@code delay}: how many ticks after the tick it was committed on the window starts. A
     * prefetched window (the curve after the one being published) has a positive delay; the
     * shader prefers, among started windows, the one committed last, so a prefetched curve
     * that an interruption replaced is never played.
     */
    private record Entry(RuntimePoseWindow window,int generation,byte[] bytes,int delay) {
        int start(){return (int)window.start();}
        int end(){return start()+window.duration();}
        int commit(){return start()-delay;}
    }
    /** A complete cycle in the ring that the shader repeats; {@code stop} is 0 while it is open. */
    private record BoneLoop(int base,int period,int ref,int stop) {
        boolean covers(Entry entry){return entry.start()>=base && entry.start()<base+period;}
    }

    private final RuntimePoseDefinition definition;
    private final List<RuntimePoseWindow.Bone> bones;
    private final byte[] palette;
    private final double compiledScale;
    private final Point anchor;
    private final int historyEnd;
    private final ArrayDeque<Entry> windows=new ArrayDeque<>();
    private int generation;
    private boolean denseHistory,layoutChanged,anchorMoved;
    private PoseSnapshot committed;
    private int sequence;
    private double rootToleranceScale=1;
    private int rootPlanned=-1;
    private PoseSnapshot.Root rootBefore;
    private final byte[] rootTrackBytes=new byte[ROOT_TRACK_BYTES];
    private final NativeRootFrame[] rootFrames=new NativeRootFrame[ROOT_KEYS];
    private final PoseSnapshot.Root[] rootSources=new PoseSnapshot.Root[ROOT_KEYS];
    private final int[] rootSequences=new int[ROOT_KEYS];
    private AnalyticRoot analyticRoot;
    private BoneLoop boneLoop;

    /** @param initialHeld a one-tick window that holds {@code initial}, or null to sample it */
    NativePoseStream(RuntimePoseDefinition definition,PoseSnapshot initial,RuntimePoseWindow initialHeld) {
        this(definition,initial.root().position(),true);
        start(initial,initialHeld);
    }
    /** No history yet: the caller fills it. */
    private NativePoseStream(RuntimePoseDefinition definition,Point anchor,boolean denseHistory) {
        this.definition=definition;this.anchor=anchor;this.denseHistory=denseHistory;
        bones=definition.bones();palette=definition.palette();
        compiledScale=(double)(float)definition.scale();
        historyEnd=NativeBoneGlow.offset(bones.size(),definition.nativeBandBytes())-ROOT_TRACK_BYTES;
        if(historyEnd<RuntimePoseTransport.SLOT_BYTES)throw new IllegalArgumentException("Native root track reservation");
        Arrays.fill(rootTrackBytes,palette[0]);Arrays.fill(rootSequences,-1);
    }
    private void start(PoseSnapshot initial,RuntimePoseWindow initialHeld) {
        committed=initial;
        var held=initialHeld==null?RuntimePoseWindow.between(bones,0,initial,initial):initialHeld.atStart(0).withRoot(initial.root());
        if(!held.matchesEndpoint(initial))throw new UnsupportedOperationException("Held native pose exceeds spatial error budget");
        if(initialHeld!=null && (held.duration()!=1 || !RuntimePoseWindow.spatialError(bones,held.pose(0),initial).within(.5)))
            throw new UnsupportedOperationException("Initial native expression differs from current pose");
        Entry entry;
        try {entry=entry(held,0,0);}
        catch(DenseOverflow overflow){denseHistory=false;entry=entry(held,0,0);}
        windows.add(entry);generation=1;
        writeRootKey(0,initial.root());
    }
    /** New clock epoch on the same carrier; every old clock selects this held endpoint. */
    NativePoseStream restartHeld() {
        var next=new NativePoseStream(definition,anchor,denseHistory);
        next.start(committed,heldCurrent());
        return next;
    }
    private RuntimePoseWindow heldCurrent() {
        try {return RuntimePoseWindow.between(bones,0,committed,committed);}
        catch(RuntimePoseWindow.FixedRange range) {
            var last=windows.getLast();
            if(last.window().hasExpressions()) {
                var candidate=last.window().frozenBoundary(sequence-last.start()).withRoot(committed.root());
                if(candidate.matchesEndpoint(committed))return candidate;
            }
            throw range;
        }
    }

    /** True when the next commit needs a fresh epoch: a field is about to run out of digits. */
    boolean exhausted(){return sequence>=MAX_ORBIT_SEQUENCE-1 || generation>=MAX_GENERATION;}
    boolean denseHistory(){return denseHistory;}
    Point anchor(){return anchor;}
    int sequence(){return sequence;}
    int slotCount(){return historyEnd/slotBytes();}
    private int slotBytes(){return denseHistory?definition.nativeDenseSlotBytes():RuntimePoseTransport.SLOT_BYTES;}
    private int slot(Entry entry){return Math.floorMod(entry.generation(),slotCount());}
    PoseSnapshot committed(){return committed;}
    /** The nearest viewer is {@code blocks} away; see {@link #ROOT_TOLERANCE_DISTANCE}. */
    void viewerDistance(double blocks) {
        rootToleranceScale=Double.isFinite(blocks)?Math.clamp(blocks/ROOT_TOLERANCE_DISTANCE,NEAREST_TOLERANCE,1.8):1;
    }

    // ---- Root track ----
    /** Exact quantized analytic root trajectory matching mapAnalyticRoot in native_lookahead_shader.py. */
    private record AnalyticRoot(int t0,int posExp,int[] fixed,Quaternion q0,double[] spin,double ratio,
                                double[] c,double[] a,double[] b,double[] w,Point pivot) {
        /**
         * Rounds a trajectory to what the map can hold: per axis {@code c + a*cos(wt) + b*sin(wt)},
         * or {@code c + (a + b*t)*t} where w is 0. Null when a value does not fit its digits.
         * Those polynomial axes scale a and b by 64 for 1/1,048,576 blocks/tick precision.
         */
        static AnalyticRoot quantized(int t0,int maximumExponent,Quaternion q0,double[] spin,double ratio,
                                      double[] c,double[] a,double[] b,double[] w,Point pivot) {
            double maxMag=0;
            for(int i=0;i<3;i++) {
                double mul=w[i]>0?1:64;
                maxMag=Math.max(maxMag,Math.max(Math.abs(c[i]),Math.max(Math.abs(a[i]*mul),Math.abs(b[i]*mul))));
            }
            int posExp=0;
            while(posExp<=maximumExponent && maxMag>=Math.scalb(63.5,posExp))posExp++;
            if(posExp>maximumExponent)return null;
            double posScale=Math.scalb(1d,posExp);
            double[] values={q0.x(),q0.y(),q0.z(),q0.w(),spin[0]*64,spin[1]*64,spin[2]*64,ratio,0,0,0,0,0,0,0,0,0,0,0,0};
            for(int i=0;i<3;i++) {
                double mul=w[i]>0?1:64;
                values[8+i]=c[i]/posScale;values[11+i]=a[i]*mul/posScale;values[14+i]=b[i]*mul/posScale;values[17+i]=w[i]*64;
            }
            int[] fixed=new int[values.length];double[] v=new double[values.length];
            for(int i=0;i<values.length;i++) {
                double f=Math.rint(values[i]*16384d)+1048576d;
                if(!Double.isFinite(values[i]) || f<0 || f>=2097152d)return null;
                fixed[i]=(int)f;v[i]=(fixed[i]-1048576)/16384d;
            }
            double[] qc=new double[3],qa=new double[3],qb=new double[3],qw=new double[3];
            for(int i=0;i<3;i++) {
                if(w[i]>0 && fixed[17+i]<=1048576)return null;
                qw[i]=v[17+i]/64d;double s=qw[i]>0?posScale:posScale/64d;
                qc[i]=v[8+i]*posScale;qa[i]=v[11+i]*s;qb[i]=v[14+i]*s;
            }
            return new AnalyticRoot(t0,posExp,fixed,new Quaternion(v[0],v[1],v[2],v[3]),
                    new double[]{v[4]/64d,v[5]/64d,v[6]/64d},v[7],qc,qa,qb,qw,pivot);
        }
        /** The same motion relative to another anchor. */
        AnalyticRoot shifted(Point from,Point to,int maximumExponent) {
            return quantized(t0,maximumExponent,q0,spin,ratio,
                    new double[]{c[0]+(from.x()-to.x()),c[1]+(from.y()-to.y()),c[2]+(from.z()-to.z())},a,b,w,pivot);
        }
        PoseSnapshot.Root poseAt(double sequence,Point anchor,double compiledScale) {
            double t=sequence-t0;double[] p=new double[3];
            for(int i=0;i<3;i++)p[i]=w[i]>0?c[i]+a[i]*Math.cos(w[i]*t)+b[i]*Math.sin(w[i]*t):c[i]+(a[i]+b[i]*t)*t;
            double speed=Math.sqrt(spin[0]*spin[0]+spin[1]*spin[1]+spin[2]*spin[2]);
            var rotation=q0;
            if(speed>1e-7) {
                double half=0.5*speed*t,s=Math.sin(half)/speed;
                rotation=new Quaternion(spin[0]*s,spin[1]*s,spin[2]*s,Math.cos(half)).multiply(q0);
            }
            return new PoseSnapshot.Root(anchor.add(p[0],p[1],p[2]),pivot,
                    NativeRootFrame.unit(rotation).multiply(NativeRootFrame.BASE),compiledScale*ratio);
        }
    }
    private void writeAnalyticRoot(AnalyticRoot root) {
        int at=ANALYTIC_ROOT_OFFSET;
        rootTrackBytes[at]=palette[1];
        digits(rootTrackBytes,at+1,3,root.t0());
        rootTrackBytes[at+4]=palette[1+root.posExp()];
        for(int i=0;i<root.fixed().length;i++)digits(rootTrackBytes,at+5+i*3,3,root.fixed()[i]);
        analyticRoot=root;
    }
    private PoseSnapshot.Root analyticPose(double at){return analyticRoot.poseAt(at,anchor,compiledScale);}
    /** Ends the trajectory at {@code next}: the keys the delayed clock can still reach take over. */
    private void endAnalyticRoot(int next) {
        for(int k=Math.max(analyticRoot.t0(),next-playbackLag()-5);k<next;k++)writeRootKey(k,analyticPose(k));
        analyticRoot=null;
        Arrays.fill(rootTrackBytes,ANALYTIC_ROOT_OFFSET,ANALYTIC_ROOT_OFFSET+ANALYTIC_ROOT_BYTES,palette[0]);
    }
    private int playbackLag(){return definition.playbackLagTicks();}
    private void writeBoneLoop(BoneLoop loop) {
        boneLoop=loop;
        int at=BONE_LOOP_OFFSET;
        if(loop==null){Arrays.fill(rootTrackBytes,at,at+BONE_LOOP_BYTES,palette[0]);return;}
        rootTrackBytes[at]=palette[1];
        digits(rootTrackBytes,at+1,3,loop.base());
        digits(rootTrackBytes,at+4,2,loop.period());
        digits(rootTrackBytes,at+6,3,loop.ref());
        digits(rootTrackBytes,at+9,3,loop.stop());
    }
    /** Try to fit an exact closed-form trajectory starting at {@code t0}, or null. */
    private AnalyticRoot fitAnalyticRoot(int t0,PoseSnapshot.Root actual,Point velocity,Point acceleration,Quaternion step,double[] recurring) {
        if(!actual.pivot().samePoint(Vec.ZERO))return null;
        boolean stationary=velocity.length()<1e-7 && acceleration.length()<1e-7;
        boolean harmonic=recurring!=null && (recurring[0]<2-1e-6 || recurring[1]<2-1e-6 || recurring[2]<2-1e-6);
        boolean slowLinear=recurring!=null && !harmonic && acceleration.length()<1e-6 && velocity.length()<0.95;
        if(!stationary && !harmonic && !slowLinear)return null;
        var relative=actual.position().sub(anchor);
        double[] c=axes(relative),a=axes(velocity),b=new double[3],w=new double[3],acc=axes(acceleration);
        if(harmonic)for(int axis=0;axis<3;axis++) {
            double m=recurring[axis];
            if(m<2-1e-6) {
                double omega=Math.acos(Math.clamp(m*0.5,-1,1)),sinW=Math.sin(omega);
                if(omega<0.002 || sinW<1e-6)return null;
                double x0=recent(0)[axis],u1=recent(1)[axis]-x0,u2=recent(2)[axis]-x0;
                a[axis]=(m*u1-u2)/(2.0-m);
                b[axis]=(a[axis]*(m*0.5-1.0)-u1)/sinW;
                c[axis]-=a[axis];w[axis]=omega;
            } else if(Math.abs(acc[axis])>1e-5)return null;
        }
        // Relative to the compiled geometry, like the keys: see NativeRootFrame.
        var rotation=NativeRootFrame.unit(actual.rotation()).multiply(new Quaternion(0,1,0,0));
        // Angular velocity: axis * angle per tick, for the shorter way round.
        double sign=step.w()<0?-1:1,sx=sign*step.x(),sy=sign*step.y(),sz=sign*step.z();
        double sinH=Math.sqrt(sx*sx+sy*sy+sz*sz);
        double[] spin=new double[3];
        if(sinH>1e-7) {
            double angle=2.0*Math.atan2(sinH,sign*step.w());
            spin=new double[]{sx/sinH*angle,sy/sinH*angle,sz/sinH*angle};
        }
        var candidate=AnalyticRoot.quantized(t0,definition.nativeRootTranslationExponent(),rotation,spin,actual.scale()/compiledScale,c,a,b,w,actual.pivot());
        // Must accurately match actual at t=0 and recent history (t=-1, t=-2) within tight tolerance.
        if(candidate==null || !closeRoots(candidate.poseAt(t0,anchor,compiledScale),actual,0.5))return null;
        if(!stationary && recentCount>=3)for(int back=1;back<=2;back++) {
            double[] x=recent(back);
            if(candidate.poseAt(t0-back,anchor,compiledScale).position().distance(x[0],x[1],x[2])>0.002)return null;
        }
        return candidate;
    }
    private static double[] axes(Point p){return new double[]{p.x(),p.y(),p.z()};}

    private void writeRootKey(int key,PoseSnapshot.Root root) {
        var ideal=NativeRootFrame.from(root,anchor,compiledScale);
        var quantized=ideal.quantized(definition.nativeRootTranslationExponent());
        // At the finest scale nothing is more exact: a restart would round the same way. Refusing
        // would freeze a large model at some headings until it reaches less far.
        if(quantized.translationExponent()>0 && !quantized.sameValues(ideal)) {
            double radius=windows.getLast().window().modelRadiusBound()*Math.abs(compiledScale)/4;
            if(quantized.errorBound(ideal,radius)>Math.min(RuntimePoseWindow.POSITION_LIMIT/2,RuntimePoseWindow.JOINT_LIMIT/4))
                throw new UnsupportedOperationException("Native root quantization exceeds spatial error budget");
        }
        int index=Math.floorMod(key,ROOT_KEYS),at=index*ROOT_KEY_STRIDE;
        rootTrackBytes[at]=palette[key&127];rootTrackBytes[at+1]=palette[1+quantized.translationExponent()];
        quantized.encode(rootTrackBytes,at+2,palette);
        rootFrames[index]=quantized;rootSources[index]=root;rootSequences[index]=key;
    }
    private void correctRootKey(int key,PoseSnapshot.Root actual) {
        // A root the map cannot hold keeps its predicted key.
        try {writeRootKey(key,actual);}catch(UnsupportedOperationException outsideEncoding){}
    }
    private boolean hasRootKey(int key){return key>=0 && rootSequences[Math.floorMod(key,ROOT_KEYS)]==key;}
    private PoseSnapshot.Root rootSource(int key){return rootSources[Math.floorMod(key,ROOT_KEYS)];}
    private NativeRootFrame rootFrame(int key){return hasRootKey(key)?rootFrames[Math.floorMod(key,ROOT_KEYS)]:null;}
    /** Writes the keys after {@code from} up to {@code through}, as far as they can be encoded. */
    private void planRoot(int from,int through,java.util.function.IntFunction<PoseSnapshot.Root> roots) {
        rootPlanned=from;
        for(int key=from+1;key<=through;key++) {
            var root=roots.apply(key);
            if(root==null)return;
            try {writeRootKey(key,root);}catch(UnsupportedOperationException outsideEncoding){return;}
            rootPlanned=key;
        }
    }
    /**
     * Commits the root of one tick. Every change to the map makes the client rebuild that map's
     * whole texture, so a key per tick costs a moving crowd most of its frame time. Instead the
     * next ticks are written ahead by continuing the current motion, and a tick whose real root
     * matches its prediction writes nothing. A wrong prediction is overwritten here, several
     * ticks before the delayed clock reaches it, so it is never shown.
     */
    private void commitRoot(int next,PoseSnapshot.Root actual,boolean mapChangesAnyway) {
        var previous=committed.root();var before=rootBefore;rootBefore=previous;
        rememberRoot(next,actual.position());
        if(analyticRoot!=null && next>=analyticRoot.t0() && closeRoots(analyticPose(next),actual,Math.min(0.8,rootToleranceScale)))return;
        boolean matches=analyticRoot==null && next<=rootPlanned && hasRootKey(next) && closeRoots(rootSource(next),actual,rootToleranceScale);
        // A new curve is being written to the map this tick. Renew the keys with it, so the two
        // run out together and the map changes once per curve instead of twice.
        if(matches && !(mapChangesAnyway && rootPlanned-next<ROOT_AHEAD-1))return;
        if(analyticRoot!=null)endAnalyticRoot(next);
        // The delayed clock has not reached the last two ticks either. Put them right as well, so
        // the error leaves where it was still small instead of in one visible step.
        if(before!=null && hasRootKey(next-2))correctRootKey(next-2,before);
        if(hasRootKey(next-1))correctRootKey(next-1,previous);
        // Always reach the whole way: keys overwritten after a wrong prediction cost bytes, but
        // keys that run out cost another map change, and a map change costs the client a
        // whole texture rebuild.
        writeRootKey(next,actual);rootPlanned=next;
        var velocity=actual.position().sub(previous.position());
        if(!previous.pivot().samePoint(actual.pivot()) || previous.scale()!=actual.scale() || velocity.length()>4) {
            // Not a prediction: the next tick writes its own root whatever it is.
            planRoot(next,next+ROOT_HELD,key->actual);rootPlanned=next;return;
        }
        Point acceleration=before==null?Vec.ZERO:velocity.sub(previous.position().sub(before.position()));
        // A change of direction is not a trend: continue it only while it is small.
        if(acceleration.length()>velocity.length()/2)acceleration=Vec.ZERO;
        var p=previous.rotation();
        var turn=actual.rotation().multiply(new Quaternion(-p.x(),-p.y(),-p.z(),p.w()));
        var step=Math.abs(turn.w())<.9?new Quaternion(0,0,0,1):turn; // More than ~50 degrees a tick is a jump.
        // A turn that tightens or eases off keeps doing so: without this a dragon on an ellipse
        // drifts off its heading within a few ticks, and its tail shows it most.
        var tightening=new Quaternion(0,0,0,1);
        if(before!=null && step==turn) {
            var q=before.rotation();
            var last=p.multiply(new Quaternion(-q.x(),-q.y(),-q.z(),q.w()));
            var change=step.multiply(new Quaternion(-last.x(),-last.y(),-last.z(),last.w()));
            if(change.w()<0)change=new Quaternion(-change.x(),-change.y(),-change.z(),-change.w());
            double bend=Math.sqrt(1-Math.min(1,change.w()*change.w())),speed=Math.sqrt(1-Math.min(1,step.w()*step.w()));
            if(bend<=speed/8)tightening=change;
        }
        double[] recurring=stepMultipliers();
        // The closed form only knows a steady turn.
        var fitted=Math.abs(tightening.w())<1-1e-11?null:fitAnalyticRoot(next,actual,velocity,acceleration,step,recurring);
        if(fitted!=null){writeAnalyticRoot(fitted);rootPlanned=next+ROOT_AHEAD;return;}
        double[][] steps=new double[3][];double[] along=recurring==null?null:recent(0).clone();
        if(recurring!=null)for(int axis=0;axis<3;axis++)
            steps[axis]=new double[]{recent(1)[axis]-recent(2)[axis],recent(0)[axis]-recent(1)[axis]};
        var rotation=new Quaternion[]{actual.rotation(),step};
        var tighter=tightening;
        var trend=acceleration;
        planRoot(next,next+ROOT_AHEAD,key->{
            int k=key-next;
            rotation[1]=NativeRootFrame.unit(tighter.multiply(rotation[1]));
            rotation[0]=NativeRootFrame.unit(rotation[1].multiply(rotation[0]));
            Point position=actual.position().add(velocity.mul(k)).add(trend.mul(k*(k+1)/2.0));
            if(recurring!=null) {
                // The steps follow a recurrence on every axis: continue it instead.
                for(int axis=0;axis<3;axis++){double d=recurring[axis]*steps[axis][1]-steps[axis][0];steps[axis][0]=steps[axis][1];steps[axis][1]=d;along[axis]+=d;}
                position=new Vec(along[0],along[1],along[2]);
            }
            return new PoseSnapshot.Root(position,actual.pivot(),rotation[0],actual.scale());
        });
    }
    /**
     * Root positions of the last few ticks, oldest first, for {@link #stepMultipliers}. Positions
     * are in world space, so a new carrier keeps them.
     */
    private final double[][] recentRoots=new double[RECENT_ROOTS][];
    private final int[] recentSequences=new int[RECENT_ROOTS];
    private int recentCount;
    private static final int RECENT_ROOTS=7;
    /** A fitted recurrence must reproduce every remembered step this closely, in blocks. */
    private static final double RECURRENCE_TOLERANCE=1e-4;
    /** The remembered position {@code back} ticks before the newest. */
    private double[] recent(int back){return recentRoots[recentCount-1-back];}
    private void rememberRoot(int sequence,Point position) {
        if(recentCount==RECENT_ROOTS) {
            System.arraycopy(recentRoots,1,recentRoots,0,RECENT_ROOTS-1);System.arraycopy(recentSequences,1,recentSequences,0,RECENT_ROOTS-1);
            recentCount--;
        }
        recentRoots[recentCount]=axes(position);recentSequences[recentCount++]=sequence;
    }
    /**
     * For each axis, the {@code m} of {@code step(k+1) = m*step(k) - step(k-1)} that the steps of
     * the last few ticks follow, or null when they follow none. With {@code m = 2} it continues
     * a constant acceleration, as a model speeding up in a straight line does. Below 2 the steps
     * turn back like a sine: walking a circle or bobbing in flight, which a constant
     * acceleration drifts away from within a few ticks.
     */
    private double[] stepMultipliers() {
        if(recentCount<RECENT_ROOTS)return null;
        for(int i=1;i<RECENT_ROOTS;i++)if(recentSequences[i]!=recentSequences[i-1]+1)return null;
        var multipliers=new double[3];
        for(int axis=0;axis<3;axis++) {
            var steps=new double[RECENT_ROOTS-1];
            for(int i=1;i<RECENT_ROOTS;i++)steps[i-1]=recentRoots[i][axis]-recentRoots[i-1][axis];
            double numerator=0,denominator=0;
            for(int i=2;i<steps.length;i++){numerator+=(steps[i]+steps[i-2])*steps[i-1];denominator+=steps[i-1]*steps[i-1];}
            double m=denominator<1e-12?2:numerator/denominator;
            if(!(m>=1.75 && m<=2))return null; // Faster than about a radian a tick is no trend.
            for(int i=2;i<steps.length;i++)if(Math.abs(steps[i]+steps[i-2]-m*steps[i-1])>RECURRENCE_TOLERANCE)return null;
            multipliers[axis]=m;
        }
        return multipliers;
    }
    private static boolean closeRoots(PoseSnapshot.Root planned,PoseSnapshot.Root actual,double scale) {
        var a=planned.rotation();var b=actual.rotation();
        double dot=Math.abs(a.x()*b.x()+a.y()*b.y()+a.z()*b.z()+a.w()*b.w());
        return planned.scale()==actual.scale() && planned.pivot().samePoint(actual.pivot())
                && planned.position().distance(actual.position())<=ROOT_POSITION_TOLERANCE*scale && 1-dot<=ROOT_ROTATION_TOLERANCE*scale*scale;
    }
    /** Mirrors the shader: active analytic trajectory if whole >= t0, else discrete keys. */
    private PoseSnapshot.Root rootAt(double progress) {
        int whole=(int)Math.floor(progress);
        if(analyticRoot!=null && whole>=analyticRoot.t0())return analyticPose(progress);
        var a=rootFrame(whole);var b=rootFrame(whole+1);
        if(a==null && b==null)a=rootFrame(whole-1);
        if(a==null)a=b;if(b==null)b=a;
        return a==null?committed.root():NativeRootFrame.interpolate(a,b,progress-whole).root(anchor,compiledScale);
    }
    /** The root positions the keys from this tick through {@code through} predict, as far as they are written. */
    List<Point> plannedPath(int through) {
        var path=new ArrayList<Point>();
        if(analyticRoot!=null)for(int key=sequence;key<=through;key++)path.add(analyticPose(key).position());
        else for(int key=sequence;key<=Math.min(through,rootPlanned);key++)if(hasRootKey(key))path.add(rootSource(key).position());
        return path;
    }

    // ---- Committing ticks ----
    boolean canStartPeriodicLoop(){return boneLoop==null && slotCount()>=5;}
    void advance(PoseSnapshot current,RuntimePoseWindow past,RuntimePoseWindow ahead) {advance(current,past,ahead,List.of());}
    /**
     * Commits one server tick: the clock target becomes this tick and its root key is written.
     * {@code past} is an optional bone curve for the tick that just ended (motion that could only
     * be observed); {@code ahead} is one that starts at this tick and is published before it is
     * played, and {@code following} are curves that each start where the one before ends. Each
     * one more per map change makes a crowd's maps change that much less often, which is what
     * the client spends most of its frame on: every change makes it rebuild that map's whole
     * texture.
     */
    void advance(PoseSnapshot current,RuntimePoseWindow past,RuntimePoseWindow ahead,List<RuntimePoseWindow> following) {
        requireSequence();
        if(!following.isEmpty() && ahead==null)throw new IllegalArgumentException("A prefetched curve follows a published one");
        int next=sequence+1;
        boolean looping=boneLoop!=null && boneLoop.stop()==0;
        // Fast path: continuing an open periodic bone loop writes zero bone slots and only bumps
        // loopRef every 400 ticks (20 s) so the 1024-tick orbit clock stays centered.
        if(looping && past==null && ahead==null) {
            if(next-boneLoop.ref()>=BONE_LOOP_REF_STEP)writeBoneLoop(new BoneLoop(boneLoop.base(),boneLoop.period(),next,0));
            commit(current,false,List.of(),List.of());
            return;
        }
        // Clear a stopped loop once every lagged viewer clock is safely past its stop tick.
        if(boneLoop!=null && !looping && next>=boneLoop.stop()+playbackLag()+2)writeBoneLoop(null);
        int oldest=ahead==null?next-playbackLag()-2:Math.max(next-playbackLag()-2,next-definition.committedFloorTicks());
        retireThrough(oldest);
        var placed=new ArrayList<RuntimePoseWindow>(2+following.size());var delays=new ArrayList<Integer>(2+following.size());
        if(past!=null){placed.add(past.atStart(sequence));delays.add(0);}
        if(ahead!=null){placed.add(ahead.atStart(next));delays.add(0);}
        int delay=ahead==null?0:ahead.duration();
        for(var curve:following) {
            if(delay>MAX_PREFETCH_DELAY)throw new IllegalArgumentException("A prefetched curve starts too late");
            placed.add(curve.atStart(next+delay));delays.add(delay);delay+=curve.duration();
        }
        // An open loop ends where the bridge or new window starts: frames before that still wrap through it.
        int stop=looping?past!=null?sequence:next:boneLoop==null?0:boneLoop.stop();
        var superseded=superseded(placed,oldest,stop);
        var remaining=new ArrayList<>(windows);remaining.removeAll(superseded);
        int firstGeneration=generation;
        if(!superseded.isEmpty() && !remaining.isEmpty()) {
            int lastKept=remaining.getLast().generation();
            if(superseded.stream().allMatch(entry->entry.generation()>lastKept))firstGeneration=lastKept+1;
        }
        List<Entry> added;boolean resized=false;
        try {added=entries(placed,delays,firstGeneration);requireRoom(remaining,added);}
        catch(DenseOverflow overflow) {
            // A single atomic map replacement can change the slot size while keeping every curve
            // the clock can still reach, as long as the smaller ring has room for them.
            int needed=remaining.size()+placed.size()+(delays.stream().anyMatch(d->d>0)?1:0);
            if(needed>historyEnd/RuntimePoseTransport.SLOT_BYTES)throw new HistoryPressure();
            denseHistory=false;
            try {
                remaining.replaceAll(old->entry(old.window(),old.generation(),old.delay()));
                added=entries(placed,delays,firstGeneration);
                requireRoom(remaining,added);
            } finally {denseHistory=true;}
            // Every retained curve is replaced by its full-size copy, once nothing can fail any more.
            remaining.addAll(added);added=remaining;superseded=List.copyOf(windows);resized=true;
        }
        if(looping)writeBoneLoop(new BoneLoop(boneLoop.base(),boneLoop.period(),boneLoop.ref(),stop));
        commit(current,ahead!=null,superseded,added);
        if(resized){denseHistory=false;layoutChanged=true;}
    }
    /** Publishes a complete validated periodic bone cycle once and enables shader tick-wrapping. */
    void advancePeriodicLoop(PoseSnapshot current,RuntimePoseWindow past,List<RuntimePoseWindow> cycle,int period) {
        if(!canStartPeriodicLoop())throw new IllegalStateException("Cannot start periodic bone loop");
        requireSequence();
        if(cycle.isEmpty() || period<1 || period>16383)throw new IllegalArgumentException("Invalid periodic bone loop");
        int next=sequence+1;
        retireThrough(Math.max(next-playbackLag()-2,next-definition.committedFloorTicks()));
        var placed=new ArrayList<RuntimePoseWindow>(1+cycle.size());var delays=new ArrayList<Integer>(1+cycle.size());
        if(past!=null){placed.add(past.atStart(sequence));delays.add(0);}
        int offset=0;
        for(var curve:cycle){placed.add(curve.atStart(next+offset));delays.add(Math.min(offset,127));offset+=curve.duration();}
        var superseded=superseded(placed,next,0);
        var remaining=new ArrayList<>(windows);remaining.removeAll(superseded);
        var added=entries(placed,delays,generation);
        requireRoom(remaining,added);
        writeBoneLoop(new BoneLoop(next,period,next,0));loopBegins=true;
        commit(current,true,superseded,added);
    }
    private void requireSequence() {
        if(sequence>=MAX_ORBIT_SEQUENCE)throw new UnsupportedOperationException("Native pose sequence exhausted");
    }
    private boolean inLoop(Entry entry){return boneLoop!=null && boneLoop.covers(entry);}
    /** Whether a clock from {@code target} on still plays this curve as part of the loop, which ends at {@code stop} or, when 0, never. */
    private boolean loopPlays(Entry entry,int target,int stop) {
        if(!inLoop(entry))return false;
        if(stop==0)return true;
        for(int clock=Math.max(target,boneLoop.base());clock<stop;clock++) {
            int at=boneLoop.base()+(clock-boneLoop.base())%boneLoop.period()-entry.start();
            if(at>=0 && at<entry.window().duration())return true;
        }
        return false;
    }
    /**
     * A curve published now replaces every unplayed curve that starts no earlier: the shader
     * prefers the later commit, and of two for one tick the later generation, so it would never
     * select the older one again. That includes a curve published last tick and interrupted by
     * this one: keeping it would fill a five-slot ring and leave no room for the bridge. And it
     * includes the curves of a loop that ends before it comes round to them again.
     */
    private List<Entry> superseded(List<RuntimePoseWindow> placed,int target,int stop) {
        if(placed.isEmpty())return List.of();
        long earliest=placed.getFirst().start();
        return windows.stream().filter(entry->entry.start()>=earliest && !loopPlays(entry,target,stop)).toList();
    }
    /** The ring holds windows by generation; live generations must span fewer than its slots. */
    private void requireRoom(List<Entry> remaining,List<Entry> added) {
        if(added.isEmpty())return;
        int oldest=(remaining.isEmpty()?added:remaining).getFirst().generation();
        if(added.getLast().generation()-oldest>=slotCount())throw new HistoryPressure();
    }
    private void commit(PoseSnapshot current,boolean curvesChange,List<Entry> superseded,List<Entry> added) {
        commitRoot(sequence+1,current.root(),curvesChange);
        windows.removeAll(superseded);windows.addAll(added);
        if(!added.isEmpty())generation=added.getLast().generation()+1;
        committed=current;sequence++;
    }
    /**
     * Entries for new windows at the next generations. Slot zero also carries per-map fields
     * (appearance, outline height) in its header, so a prefetched window, whose delay digit
     * sits there, skips the generation that would place it in slot zero.
     */
    private List<Entry> entries(List<RuntimePoseWindow> placed,List<Integer> delays,int firstGeneration) {
        var added=new ArrayList<Entry>(placed.size());int at=firstGeneration;
        for(int i=0;i<placed.size();i++) {
            int delay=delays.get(i);
            if(delay>0 && Math.floorMod(at,slotCount())==0)at++;
            added.add(entry(placed.get(i),at++,delay));
        }
        return added;
    }
    /** Drops the curves that no clock from {@code target} on plays. */
    private void retireThrough(int target) {
        if(windows.size()<2)return;
        int stop=boneLoop==null?0:boneLoop.stop();
        // Until a stopped loop ends, only its own curves play.
        int from=stop>0 && target>=boneLoop.base()?Math.max(target,stop):target;
        List<Entry> done=null;
        for(var entry:windows)if(outranked(entry,from) && !loopPlays(entry,target,stop)) {
            if(done==null)done=new ArrayList<>();
            done.add(entry);
        }
        if(done!=null)windows.removeAll(done);
    }
    /** Whether every clock from {@code target} on that has reached this curve plays another, see {@link #selected}. */
    private boolean outranked(Entry entry,int target) {
        int latest=Math.max(target,entry.start());
        for(var other:windows)if(other.start()<=latest && ORDER.compare(other,entry)>0)return true;
        return false;
    }
    /**
     * The shader clamps every clock to the newest committed tick minus the pack's floor. Older
     * curves cannot contribute any vertex, even without client receipts.
     */
    void retireBeforeCommittedFloor(){retireThrough(Math.max(0,sequence-definition.committedFloorTicks()));}

    // ---- Encoding ----
    private Entry entry(RuntimePoseWindow window,int generation,int delay) {
        var motion=window.encode(palette);
        byte[] bytes=motion.bytes().clone();
        bytes[0]=6;bytes[1]=18; // Marks the map as ours, whatever the palette.
        if(definition.nativeGeometryId()==0){bytes[2]=50;bytes[3]=122;}
        else digits(bytes,2,2,definition.nativeGeometryId());
        bytes[7]=palette[window.duration()];
        bytes[8]=palette[window.clockStepBand()?4:3];
        digits(bytes,9,3,window.start());
        digits(bytes,20,3,generation);
        bytes[PREFETCH_DELAY_DIGIT]=palette[delay];
        // The root track places the model, so the slot's own root frames are at rest.
        bytes[29]=palette[1];
        for(int i=0;i<2*NativeRootFrame.VALUES;i++)
            digits(bytes,motion.end()+i*3,3,i%NativeRootFrame.VALUES>=6?1048576+16384:1048576);
        digits(bytes,34,2,motion.end());
        int length=motion.end()+NativePoseEncoder.TRAILER_BYTES,format=motion.format();
        // Unsigned radius, rounded outward at 1/256 block. Unsupported bounds
        // keep the exact unbounded representation rather than clipping a model.
        double radius=window.modelRadiusBound()*Math.abs(compiledScale)/4;
        double outward=Math.ceil((radius*(1+1e-5)+1d/16)*256);
        if(Double.isFinite(outward) && outward>0 && outward<2097152 && length+BOUND_BYTES<=slotBytes()) {
            digits(bytes,length,BOUND_BYTES,(long)outward);length+=BOUND_BYTES;format+=2;
        }
        if(denseHistory) {
            if(length>slotBytes())throw new DenseOverflow();
            bytes=Arrays.copyOf(bytes,slotBytes());format++;
        }
        bytes[31]=palette[format];
        digits(bytes,32,2,length);
        writeAnchor(bytes,motion.end());
        return new Entry(window,generation,bytes,delay);
    }
    /** The carrier position, which the shader reads from slot zero: Y for the outline pass, X, and the clock's Z origin. */
    private void writeAnchor(byte[] bytes,int motionEnd) {
        double y=anchor.y();
        if(!(y>=-2048 && y<2048) || Math.round(y*512)>=1048576)throw new UnsupportedOperationException("Native outline anchor outside Y protocol");
        digits(bytes,4,3,Math.round(y*512)+1048576);
        writeCoordinate(bytes,12,5,anchor.x());
        writeCoordinate(bytes,motionEnd+NativePoseEncoder.ROOT_BYTES,4,anchor.z());
    }
    /** Whole blocks in {@code blockDigits} digits, then 1/1,048,576 blocks in three. */
    private void writeCoordinate(byte[] bytes,int offset,int blockDigits,double value) {
        long block=(long)Math.floor(value);
        if(!Double.isFinite(value) || block < -33554432L || block>=33554432L)throw new UnsupportedOperationException("Native root outside coordinate protocol");
        digits(bytes,offset,blockDigits,block+33554432L);
        digits(bytes,offset+blockDigits,3,Math.round((value-block)*1048576));
    }
    private Entry anchored(Entry entry) {
        byte[] bytes=entry.bytes().clone();
        writeAnchor(bytes,entry.window().encode(palette).end());
        return new Entry(entry.window(),entry.generation(),bytes,entry.delay());
    }
    private void digits(byte[] bytes,int offset,int count,long value){PackedNativeSamples.writeDigits(bytes,offset,count,value,palette);}
    /** Re-encode retained motion against a new carrier without changing its clock or source poses. */
    NativePoseStream reanchored(Point newAnchor) {
        var next=new NativePoseStream(definition,newAnchor,denseHistory);
        next.committed=committed;next.sequence=sequence;next.generation=generation;
        next.layoutChanged=layoutChanged;next.anchorMoved=true;next.loopBegins=loopBegins;
        next.publishedChannel=publishedChannel;next.published=published==null?null:published.clone();
        next.rootToleranceScale=rootToleranceScale;next.rootBefore=rootBefore;
        next.recentCount=recentCount;
        System.arraycopy(recentRoots,0,next.recentRoots,0,recentCount);
        System.arraycopy(recentSequences,0,next.recentSequences,0,recentCount);
        // The shader only reads the anchor from slot 0. Keeping the other slots untouched
        // avoids uploading all of them again on every 8-block reanchor.
        for(var old:windows)next.windows.add(slot(old)==0?next.anchored(old):old);
        next.writeBoneLoop(boneLoop);
        var shifted=analyticRoot==null?null:analyticRoot.shifted(anchor,newAnchor,definition.nativeRootTranslationExponent());
        if(shifted!=null && !closeRoots(shifted.poseAt(sequence,newAnchor,compiledScale),analyticPose(sequence),Math.min(1.0,rootToleranceScale)))shifted=null;
        int reachable=sequence-playbackLag()-5;
        if(shifted!=null && analyticRoot.t0()<=reachable) {
            // Every reachable lagged frame is served by the trajectory: keep the keys
            // bit-identical so only the row that holds it changes.
            System.arraycopy(rootTrackBytes,0,next.rootTrackBytes,0,ANALYTIC_ROOT_OFFSET);
        } else {
            for(int i=0;i<ROOT_KEYS;i++)if(rootSequences[i]>=0 && rootSequences[i]<=sequence)next.writeRootKey(rootSequences[i],rootSources[i]);
            if(analyticRoot!=null)for(int k=Math.max(analyticRoot.t0(),reachable);k<=sequence;k++)next.writeRootKey(k,analyticPose(k));
        }
        if(shifted!=null){next.writeAnalyticRoot(shifted);next.rootPlanned=sequence+ROOT_AHEAD;}
        else if(analyticRoot!=null)next.planRoot(sequence,sequence+ROOT_AHEAD,this::analyticPose);
        else next.planRoot(sequence,rootPlanned,key->hasRootKey(key)?rootSource(key):null);
        return next;
    }

    // ---- What the client shows ----
    /** Largest distance any vertex of a retained window can be from the model's root, in model units. */
    double radiusBound() {
        double radius=0;for(var entry:windows)radius=Math.max(radius,entry.window().modelRadiusBound());
        return radius;
    }
    /**
     * True when the window playing at the committed tick has not finished: advancing the clock
     * without a new window would play more of it.
     */
    boolean curveContinues() {
        return boneLoop!=null && boneLoop.stop()==0 && sequence>=boneLoop.base() || selected(sequence).end()>sequence;
    }
    /** Shader selection among started windows: the one committed last, then the latest start, then the newest generation. */
    private Entry selected(double progress) {
        Entry selected=windows.getFirst();
        for(var entry:windows)if(entry.start()<=progress && ORDER.compare(entry,selected)>0)selected=entry;
        if(published!=null)for(var entry:published)if(entry!=null && entry.start()<=progress && ORDER.compare(entry,selected)>0)selected=entry;
        return selected;
    }
    private static final Comparator<Entry> ORDER=Comparator.comparingInt(Entry::commit).thenComparingInt(Entry::start).thenComparingInt(Entry::generation);
    /** Mirrors native shader selection among all slots of the map, including the right-hand pose at an exact boundary. */
    PoseSnapshot pose(double progress) {
        double at=progress;Entry selected=null;
        if(boneLoop!=null && progress>=boneLoop.base() && (boneLoop.stop()==0 || progress<boneLoop.stop())) {
            double wrapped=boneLoop.base()+((progress-boneLoop.base())%boneLoop.period());
            selected=(published==null?windows.stream():java.util.stream.Stream.concat(windows.stream(),Arrays.stream(published).filter(Objects::nonNull)))
                    .filter(entry->inLoop(entry) && entry.start()<=wrapped)
                    .max(Comparator.comparingInt(Entry::start).thenComparingInt(Entry::generation)).orElse(null);
            if(selected!=null)at=wrapped;
        }
        if(selected==null)selected=selected(progress);
        // A finished curve holds its last pose, but the root keeps following its own keys.
        return selected.window().pose(Math.clamp(at-selected.start(),0,selected.window().duration()),rootAt(progress));
    }
    /** The local channel in which two poses differ most, for messages. */
    static String difference(PoseSnapshot a,PoseSnapshot b) {
        double worst=0;String field="none";
        for(String name:a.boneNames()) {
            var x=a.local(name);var y=b.local(name);
            double[] errors={x.translation().distance(y.translation()),x.rotation().distance(y.rotation()),x.scale().distance(y.scale()),x.pivot().distance(y.pivot())};
            for(int i=0;i<errors.length;i++)if(errors[i]>worst){worst=errors[i];field=name+":"+i;}
        }
        return field+"="+worst;
    }

    // ---- Publishing ----
    private RuntimePoseTransport publishedChannel;
    /** What each slot of the channel holds, also a curve that was given up since. */
    private Entry[] published;
    /** A loop started that is not published yet. */
    private boolean loopBegins;

    /** The retained windows, oldest first. */
    List<byte[]> encode(){return windows.stream().map(entry->anchored(entry).bytes()).toList();}
    byte[] rootTrackImage(){return rootTrackBytes.clone();}
    void publishRootTrack(RuntimePoseTransport channel){channel.setNativeRootTrack(historyEnd,rootTrackBytes);}
    /** Immutable encoded windows are cached once; transport suppresses already published slots. */
    void publishTo(RuntimePoseTransport channel) {
        channel.beginBatch();
        try {
            if(layoutChanged || publishedChannel!=channel || published==null)published=new Entry[slotCount()];
            publishedChannel=channel;
            // The shader identifies the whole map, and reads the carrier's position, from slot
            // zero. When no curve is there, copy one to it until a later generation overwrites
            // it. The real slot of that curve remains intact.
            boolean copy=(layoutChanged || anchorMoved) && windows.stream().noneMatch(entry->slot(entry)==0);
            var changed=new TreeMap<Integer,Entry>();
            if(copy)changed.put(0,anchored(windows.getFirst()));
            for(var entry:windows)if(published[slot(entry)]!=entry)changed.put(slot(entry),entry);
            // A loop plays every slot that starts within its cycle, whenever that was committed: a
            // curve given up before the loop began must not be among them.
            var cleared=new ArrayList<Integer>();
            if(loopBegins && !layoutChanged)for(int slot=0;slot<published.length;slot++) {
                var old=published[slot];
                if(old==null || !inLoop(old) || changed.containsKey(slot) || windows.contains(old))continue;
                if(slot==0)changed.put(0,anchored(windows.getFirst()));
                else {published[slot]=null;cleared.add(slot);}
            }
            changed.forEach((slot,entry)->published[slot]=entry);
            writeSlotSummary();
            if(layoutChanged) {
                byte[] empty=new byte[slotBytes()];
                publishRootTrack(channel);
                channel.replaceNativeWindows(Arrays.stream(published).map(entry->entry==null?empty:entry.bytes()).toList());
            } else {
                changed.forEach((slot,entry)->channel.writeSlot(slot,entry.bytes()));
                byte[] none=new byte[slotBytes()];Arrays.fill(none,palette[0]);
                for(int slot:cleared)channel.writeSlot(slot,none);
                publishRootTrack(channel);
            }
            layoutChanged=anchorMoved=loopBegins=false;
        } finally {
            channel.endBatch();
        }
    }
    /** Lets the shader reject a clock beyond every slot, and bound its search, without reading each header. */
    private void writeSlotSummary() {
        int active=0,latestStart=0,latestEnd=0,latestCommit=0,committedEnd=0;
        for(int slot=0;slot<published.length;slot++) {
            var entry=published[slot];
            if(entry==null)continue;
            active=slot+1;
            int delay=slot==0?0:entry.delay();
            latestStart=Math.max(latestStart,entry.start());
            latestEnd=Math.max(latestEnd,entry.end());
            latestCommit=Math.max(latestCommit,entry.start()-delay);
            if(delay==0)committedEnd=Math.max(committedEnd,entry.end());
        }
        int at=SLOT_SUMMARY_OFFSET,end=latestEnd-latestStart,commit=latestStart-latestCommit,committed=latestEnd-committedEnd;
        if(active>DENSE_SLOT_COUNT || end>127 || commit>127 || committed>127) {
            Arrays.fill(rootTrackBytes,at,at+SLOT_SUMMARY_BYTES,palette[0]);
            return;
        }
        rootTrackBytes[at]=palette[1|(active<<1)];
        digits(rootTrackBytes,at+1,3,latestStart);
        rootTrackBytes[at+4]=palette[end];rootTrackBytes[at+5]=palette[commit];rootTrackBytes[at+6]=palette[committed];
    }
}
