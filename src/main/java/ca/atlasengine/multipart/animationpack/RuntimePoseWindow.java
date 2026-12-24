package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl.LocalPose;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.mql.ShaderExpression;

import java.util.*;
import java.util.function.DoubleFunction;
import java.util.function.Predicate;

/**
 * Quantized local-hierarchy windows shared by packet encoding, error measurement and server queries.
 * Validation measures spatial error after hierarchy composition, never Euler-angle error alone.
 * The temporal probe spacing is explicit: this is a sampled error test, not a mathematical proof
 * for arbitrary user-defined/MoLang functions. Such sources need a separate bounded predictor.
 */
@org.jetbrains.annotations.ApiStatus.Internal
public final class RuntimePoseWindow {
    static final class FixedRange extends UnsupportedOperationException {
        FixedRange(){super("Pose exceeds fixed21 range");}
    }
    public static final double POSITION_LIMIT = 1.0 / 16;
    public static final double JOINT_LIMIT = 1.0 / 64;
    private static final double PROBE_STEP = 1.0 / 16; // 320 Hz, with half the error budget reserved.
    public static final int MAX_TICKS = 8;
    /** Compiled shader-expression windows can span up to 120 ticks (6 s) in one 7-bit span header. */
    public static final int MAX_EXPRESSION_TICKS = 120;
    public static final int MAX_NATIVE_BONES=1<<14;
    private static final double DEGREE = (double) 0.017453292519943295F;

    /** Points must enclose all mesh vertices/hitbox corners in mirrored engine coordinates. */
    public record Bone(String name, String parent, Point pivot, List<Point> probes) {
        public Bone {
            Objects.requireNonNull(name); Objects.requireNonNull(pivot);
            pivot = new Vec(pivot.x(),pivot.y(),pivot.z());
            probes = probes.stream().map(p -> (Point)new Vec(p.x(),p.y(),p.z())).toList();
            if (probes.isEmpty()) throw new IllegalArgumentException("Missing spatial probes for " + name);
            for (Point p : probes) finite(p);
            finite(pivot);
        }
    }
    public record Error(double position, double joint) {
        boolean within(double fractionOfLimits) {
            return position<=POSITION_LIMIT*fractionOfLimits && joint<=JOINT_LIMIT*fractionOfLimits;
        }
        Error worst(Error other){return new Error(Math.max(position,other.position),Math.max(joint,other.joint));}
        Error scaled(double ratio){return new Error(position*ratio,joint*ratio);}
    }
    public record Fit(RuntimePoseWindow window, Error error) {}
    private final List<Bone> bones;
    private final PoseSnapshot.Rig rig;
    private final PoseSnapshot.Root root;
    private final double[][][] values;
    private final ShaderExpression[][] expressions;
    private final int[][] expressionIds;
    private final NativePiecewiseChannel[][] piecewise;
    /** Steps are drawn as a midpoint for a moment, so clock error cannot show a wrong side: see {@link #validatedClockSteps}. */
    private final boolean clockStepBand;
    private final long start;
    private final int duration;
    /** What only depends on the local curves; windows that differ in clock or root share it. */
    private static final class LocalCache {
        volatile double radius=Double.NaN;
        volatile NativePoseEncoder.Motion motion;
    }
    private final LocalCache localCache;

    private RuntimePoseWindow(List<Bone> bones,PoseSnapshot.Rig rig,PoseSnapshot.Root root,long start,int duration,double[][][] values,
                              ShaderExpression[][] expressions,int[][] expressionIds,NativePiecewiseChannel[][] piecewise,boolean clockStepBand,LocalCache localCache) {
        this.bones=bones;this.rig=rig;this.root=root;this.start=start;this.duration=duration;this.values=values;
        this.expressions=expressions;this.expressionIds=expressionIds;this.piecewise=piecewise;this.clockStepBand=clockStepBand;this.localCache=localCache;
    }
    private RuntimePoseWindow(List<Bone> bones,PoseSnapshot.Rig rig,PoseSnapshot.Root root,long start,int duration,double[][][] values,ShaderExpression[][] expressions,int[][] expressionIds) {
        this(List.copyOf(bones),rig,root,start,duration,values,expressions,expressionIds,null,false,new LocalCache());
    }
    /** The same curves elsewhere: at another clock time or under another root. */
    private RuntimePoseWindow at(long start,PoseSnapshot.Root root) {
        return new RuntimePoseWindow(bones,rig,root,start,duration,values,expressions,expressionIds,piecewise,clockStepBand,localCache);
    }
    private RuntimePoseWindow withKnots(int duration,NativePiecewiseChannel[][] piecewise,boolean clockStepBand) {
        return new RuntimePoseWindow(bones,rig,root,start,duration,values,null,null,piecewise,clockStepBand,new LocalCache());
    }

    // ---- As bytes, for CurveFile ----
    /** The curves as they are sent, without programs; clock and root are the caller's. */
    void write(java.io.DataOutput out) throws java.io.IOException {
        out.writeByte(duration);out.writeByte((piecewise==null?0:1)|(clockStepBand?2:0));out.writeShort(bones.size());
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
            if(piecewise!=null){piecewise[b][c].write(out,fixedIdentity(c));continue;}
            int first=fixed(values[0][b][c]);boolean still=true;
            for(int s=1;s<4;s++)still&=fixed(values[s][b][c])==first;
            NativePiecewiseChannel.writeNumber(out,NativePiecewiseChannel.unsigned(first-fixedIdentity(c))<<1|(still?0:1));
            if(!still)for(int s=1;s<4;s++)NativePiecewiseChannel.writeNumber(out,NativePiecewiseChannel.unsigned(fixed(values[s][b][c])-first));
        }
    }
    /** @param pose where the curve starts, for its rig and its root */
    static RuntimePoseWindow read(java.io.DataInput in,List<Bone> bones,PoseSnapshot pose) throws java.io.IOException {
        int duration=in.readByte(),flags=in.readByte();
        if(duration<1 || duration>MAX_TICKS || in.readShort()!=bones.size())throw new java.io.IOException("Not a curve of this model");
        var rig=rig(bones,pose);var root=pose.root();
        if((flags&1)!=0) {
            var knots=new NativePiecewiseChannel[bones.size()][9];
            for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++)knots[b][c]=NativePiecewiseChannel.read(in,fixedIdentity(c));
            return new RuntimePoseWindow(bones,rig,root,0,duration,null,null,null,knots,(flags&2)!=0,new LocalCache());
        }
        var values=new double[4][bones.size()][9];
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
            int number=NativePiecewiseChannel.readNumber(in),first=NativePiecewiseChannel.fixed(NativePiecewiseChannel.signed(number>>>1)+fixedIdentity(c));
            for(int s=0;s<4;s++)values[s][b][c]=decode(s==0 || (number&1)==0?first:NativePiecewiseChannel.fixed(first+NativePiecewiseChannel.signed(NativePiecewiseChannel.readNumber(in))));
        }
        return new RuntimePoseWindow(bones,rig,root,0,duration,values,null,null);
    }

    /** Source offsets are relative to start; callers must validate authored boundaries explicitly. */
    static RuntimePoseWindow sample(List<Bone> bones,long start,int duration,DoubleFunction<PoseSnapshot> source) {
        if (duration<1 || duration>MAX_TICKS) throw new IllegalArgumentException("Invalid window duration");
        return sample(bones,start,duration,source,null,null);
    }
    private static RuntimePoseWindow sample(List<Bone> bones,long start,int duration,
                                            DoubleFunction<PoseSnapshot> source,ShaderExpression[][] programs,int[][] ids) {
        var first=source.apply(0); var values=new double[4][bones.size()][9];
        for (int s=0;s<4;s++) {
            double at=s==3?duration-1e-7:duration*s/3.0;
            var pose=s==0?first:source.apply(at);
            if (!pose.root().equals(first.root())) throw new UnsupportedOperationException("Root motion needs a root window");
            for (int b=0;b<bones.size();b++) {
                double[] v=channels(localPose(pose,bones.get(b),b));
                // An expression channel never reads these sample digits. Its evaluated
                // output may exceed fixed21 even when its wire coefficients fit exactly.
                // Validate that output against the full hierarchy after installing it.
                for (int c=0;c<9;c++) {
                    if(!Double.isFinite(v[c]))throw new UnsupportedOperationException("Nonfinite local pose");
                    values[s][b][c]=decode(programs!=null && programs[b][c]!=null?fixedIdentity(c):fixed(v[c]));
                }
            }
        }
        return new RuntimePoseWindow(bones,rig(bones,first),first.root(),start,duration,values,programs,ids);
    }

    /**
     * One tick of straight motion between two poses: four exactly linear samples. Local transforms
     * are interpolated before composing parents, preserving rigid joints.
     */
    static RuntimePoseWindow between(List<Bone> bones,long start,PoseSnapshot from,PoseSnapshot to) {
        if(!from.root().equals(to.root()))throw new UnsupportedOperationException("Native pose root moved");
        var values=new double[4][bones.size()][9];
        for(int sample=0;sample<4;sample++)for(int b=0;b<bones.size();b++) {
            double[] v=channels(mix(localPose(from,bones.get(b),b),localPose(to,bones.get(b),b),sample/3d));
            for(int c=0;c<9;c++)values[sample][b][c]=decode(fixed(v[c]));
        }
        return new RuntimePoseWindow(bones,rig(bones,from),from.root(),start,1,values,null,null);
    }
    private static LocalPose localPose(PoseSnapshot pose,Bone bone,int index) {
        var local=pose.local(pose.rig().index(bone.name(),index));
        if(local.pivot().distance(bone.pivot())>1e-9)throw new UnsupportedOperationException("Runtime pivot differs from compiled geometry");
        return local;
    }
    private static LocalPose mix(LocalPose a,LocalPose b,double t) {
        return new LocalPose(a.translation().add(b.translation().sub(a.translation()).mul(t)),
                a.rotation().add(b.rotation().sub(a.rotation()).mul(t)),a.scale().add(b.scale().sub(a.scale()).mul(t)),a.pivot());
    }

    /** Try largest integer spans first. Reuse source samples across rejected candidates. */
    static Fit fit(List<Bone> bones, long start, int maximumTicks, DoubleFunction<PoseSnapshot> source) {
        if (maximumTicks<1 || maximumTicks>MAX_TICKS) throw new IllegalArgumentException("Invalid maximum span");
        var cache=new HashMap<Double,PoseSnapshot>();
        DoubleFunction<PoseSnapshot> cached=t -> cache.computeIfAbsent(t,source::apply);
        for (int duration=maximumTicks;duration>=1;duration--) {
            var fit=sample(bones,start,duration,cached).validated(cached);
            if(fit!=null)return fit;
        }
        throw new UnsupportedOperationException("No integer window satisfies spatial error limits");
    }

    /** Exact piecewise-constant channels use discrete events, never a short invented ramp.
     * Other channels retain the ordinary adaptive fitter and full-rig validation. Null when
     * no channel steps. */
    static Fit fitStepped(List<Bone> bones,DoubleFunction<PoseSnapshot> source,List<Double> boundaries) {
        var events=new ArrayList<Double>();for(int i=1;i<boundaries.size();i+=3)events.add(boundaries.get(i));
        if(events.isEmpty())return null;
        var steps=new NativePiecewiseChannel[bones.size()][9];boolean any=false;
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
            var times=new ArrayList<Double>();var values=new ArrayList<Integer>();
            values.add(channelValue(source.apply(0),bones.get(b),b,c));
            for (double at : events) {
                double eps = Math.min(1e-7, Math.min(at, 1 - at) / 4);
                int left = channelValue(source.apply(at - eps),bones.get(b),b,c);
                int right = channelValue(source.apply(at + eps),bones.get(b),b,c);
                if (Math.abs(left - right) <= 2) continue;
                int exact = channelValue(source.apply(at),bones.get(b),b,c);
                times.add(Math.abs(exact - right) <= 1 ? at : Math.nextUp(at)); values.add(right);
            }
            if(times.isEmpty())continue;
            var candidate=NativePiecewiseChannel.stepped(times.stream().mapToDouble(Double::doubleValue).toArray(),values.stream().mapToInt(Integer::intValue).toArray());
            boolean valid=true;var checks=new ArrayList<Double>(boundaries);for(int i=0;i<=128;i++)checks.add(i==128?1-1e-7:i/128d);
            for(double at:checks)if(Math.abs(channelValue(source.apply(at),bones.get(b),b,c)-fixed(candidate.evaluate(at)))>1){valid=false;break;}
            if(valid){steps[b][c]=candidate;any=true;}
        }
        if(!any)return null;
        var rig=rig(bones,source.apply(0));
        DoubleFunction<PoseSnapshot> continuous=at->{
            var original=source.apply(at);var locals=new LocalPose[bones.size()];
            for(int b=0;b<bones.size();b++) {
                var pose=original.local(original.rig().index(bones.get(b).name(),b));double[] v=channels(pose);
                for(int c=0;c<9;c++)if(steps[b][c]!=null)v[c]=steps[b][c].evaluate(0);
                locals[b]=localPose(v,pose.pivot());
            }
            return PoseSnapshot.compose(rig,locals,original.root());
        };
        var window=fitPiecewise(bones,continuous,boundaries,0).window();
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++)if(steps[b][c]!=null)window.piecewise[b][c]=steps[b][c];
        var error=window.measureWithBoundaries(source,boundaries,new double[]{-1});
        return error.within(.5)?new Fit(window,error):null;
    }
    /** Shader channel order: translation in blocks, rotation in radians, then scale. */
    private static double[] channels(LocalPose pose) {
        Point p=pose.translation(),r=pose.rotation(),s=pose.scale();
        return new double[]{p.x()/4,p.y()/4,p.z()/4,r.x()*DEGREE,r.y()*DEGREE,r.z()*DEGREE,s.x(),s.y(),s.z()};
    }
    private static LocalPose localPose(double[] v,Point pivot) {
        return new LocalPose(new Vec(v[0],v[1],v[2]).mul(4),new Vec(v[3],v[4],v[5]).div(DEGREE),new Vec(v[6],v[7],v[8]),pivot);
    }
    private static int channelValue(PoseSnapshot pose,Bone bone,int index,int channel) {
        return fixed(channels(pose.local(pose.rig().index(bone.name(),index)))[channel]);
    }
    /** These bones in their order, as the rig of the source where that is the same. */
    private static PoseSnapshot.Rig rig(List<Bone> bones,PoseSnapshot source) {
        var rig=source.rig();boolean same=rig.size()==bones.size();
        for(int b=0;same && b<bones.size();b++) {
            int parent=rig.parent(b);
            same=rig.name(b).equals(bones.get(b).name()) && Objects.equals(parent<0?null:rig.name(parent),bones.get(b).parent());
        }
        if(same)return rig;
        var parents=new HashMap<String,String>();
        for(var bone:bones)if(bone.parent()!=null)parents.put(bone.name(),bone.parent());
        return new PoseSnapshot.Rig(bones.stream().map(Bone::name).toList(),parents);
    }

    /** The same normalized curve played over {@code ticks} server ticks instead of one. Knot and
     * step times are fractions of the window, so only the span changes. */
    RuntimePoseWindow stretched(int ticks) {
        if(ticks<1 || ticks>MAX_TICKS || expressions!=null)throw new IllegalArgumentException("Invalid stretched span");
        return new RuntimePoseWindow(bones,rig,root,start,ticks,values,null,null,piecewise,clockStepBand,localCache);
    }
    /** Adaptive local knots for continuous corners that one cubic cannot represent. The
     * independent full-hierarchy test uses128 probes/tick plus every authored boundary.
     * @param deadlineNanos {@link System#nanoTime} to give up at; 0 never does */
    static Fit fitPiecewise(List<Bone> bones,DoubleFunction<PoseSnapshot> source,List<Double> boundaries,long deadlineNanos) {
        return fitPiecewise(bones,source,boundaries,deadlineNanos,window->true);
    }
    /**
     * @param usable whether a curve is small enough to send. Measuring a curve is most of the cost
     *               of a fit, so the first one that is not ends it unmeasured: closer ones need more knots.
     */
    static Fit fitPiecewise(List<Bone> bones,DoubleFunction<PoseSnapshot> source,List<Double> boundaries,long deadlineNanos,Predicate<RuntimePoseWindow> usable) {
        var times=new TreeSet<Integer>();
        for(int i=0;i<=64;i++)times.add((int)Math.round(i*NativePiecewiseChannel.END/64d));
        for(double t:boundaries)times.add((int)Math.round(t*NativePiecewiseChannel.END));
        if(times.size()>127)throw new UnsupportedOperationException("Too many piecewise boundaries");
        int[] clock=times.stream().mapToInt(Integer::intValue).toArray();
        int[][][] samples=new int[bones.size()][9][clock.length];
        for(int i=0;i<clock.length;i++) {
            if((i&7)==0 && i>0)requireTime(deadlineNanos);
            double t=clock[i]/(double)NativePiecewiseChannel.END;var pose=source.apply(i==clock.length-1?1-1e-7:t);
            for(int b=0;b<bones.size();b++) {
                double[] v=channels(pose.local(pose.rig().index(bones.get(b).name(),b)));
                for(int c=0;c<9;c++)samples[b][c][i]=fixed(v[c]);
            }
        }
        var base = sample(bones, 0, 1, source);
        var weights=new double[clock.length][];
        for(int i=0;i<clock.length;i++)weights[i]=NativePiecewiseChannel.cubicWeights(clock[i]/(double)NativePiecewiseChannel.END);
        int[][][] cubics=new int[bones.size()][9][4];double[][] cubicErrors=new double[bones.size()][9];
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
            for(int i=0;i<4;i++)cubics[b][c][i]=fixed(base.values[i][b][c]);
            cubicErrors[b][c]=NativePiecewiseChannel.cubicError(cubics[b][c],weights,samples[b][c]);
        }
        double[] suspect={-1};
        for (int tolerance : new int[]{512, 256, 128, 64, 32, 16, 8, 2, 0}) {
            requireTime(deadlineNanos);
            var channels = new NativePiecewiseChannel[bones.size()][9];
            for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
                int identity=fixedIdentity(c);boolean nearIdentity=true;
                for(int value:samples[b][c])if(Math.abs(value-identity)>tolerance){nearIdentity=false;break;}
                var knots=nearIdentity?constant(identity):NativePiecewiseChannel.simplify(clock,samples[b][c],tolerance);
                channels[b][c]=(cubicErrors[b][c]>tolerance?knots:NativePiecewiseChannel.preferCubic(knots,cubics[b][c])).normalized();
            }
            var window=base.withKnots(1,channels,false);
            if(!usable.test(window))throw new UnsupportedOperationException("Piecewise motion exceeds the slot");
            // Boundary probes are skipped once the sampled error already rejects this tolerance.
            var error=window.measureWithBoundaries(source,boundaries,suspect);
            if(error.within(.5))return new Fit(window,error);
        }
        throw new UnsupportedOperationException("Piecewise motion exceeds spatial error limits");
    }
    private static void requireTime(long deadlineNanos) {
        if(deadlineNanos!=0 && System.nanoTime()>deadlineNanos)throw new UnsupportedOperationException("Piecewise fit exceeded time limit");
    }
    private static NativePiecewiseChannel constant(int value){return new NativePiecewiseChannel(new int[]{0},new int[]{value});}

    /** Spend only measured spatial slack to remove tiny residuals when lossless packing
     * overflows. The candidate is always checked against the original source hierarchy. */
    Fit simplifyForCapacity(DoubleFunction<PoseSnapshot> source,byte[] palette,int capacity) {
        for(int tolerance:new int[]{256,64,16,4}) {
            var candidate=simplified(tolerance);
            if(!candidate.fits(palette,capacity))continue;
            var fit=candidate.validated(source);if(fit!=null)return fit;
        }
        return null;
    }
    /** This window with as little simplified as fits the slot, or null. It may exceed the error budget. */
    RuntimePoseWindow closestForCapacity(byte[] palette,int capacity) {
        for(int tolerance=4;tolerance<=1024;tolerance+=Math.max(1,tolerance/8)) {
            var candidate=simplified(tolerance);if(candidate.fits(palette,capacity))return candidate;
        }
        return null;
    }
    private RuntimePoseWindow simplified(int tolerance) {
        double[][][] simplified=new double[4][bones.size()][9];
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
            int[] v=new int[4];int identity=fixedIdentity(c);boolean defaultValue=true,constant=true;
            for(int i=0;i<4;i++){v[i]=fixed(values[i][b][c]);if(Math.abs(v[i]-identity)>tolerance)defaultValue=false;if(i>0 && Math.abs(v[i]-v[0])>tolerance)constant=false;}
            if(defaultValue)Arrays.fill(v,identity);
            else if(constant)Arrays.fill(v,v[0]);
            else {
                int p=(2*v[0]+v[3]+1)/3,q=(v[0]+2*v[3]+1)/3;
                if(Math.abs(v[1]-p)<=tolerance && Math.abs(v[2]-q)<=tolerance){v[1]=p;v[2]=q;}
            }
            for(int i=0;i<4;i++)simplified[i][b][c]=decode(v[i]);
        }
        return new RuntimePoseWindow(bones,rig,root,start,duration,simplified,null,null);
    }
    /** Remove individual low-impact channel residuals, keeping every accepted rig within
     * the original spatial budget. A globally strict tolerance need not force all bones
     * to spend equal bytes: short leaf bones often tolerate a cheaper representation. */
    Fit simplifyPiecewiseForCapacity(DoubleFunction<PoseSnapshot> source,List<Double> boundaries,byte[] palette,int capacity) {
        record Reduction(int bone,int channel,NativePiecewiseChannel value,int saved,double cost) {}
        var reductions=new ArrayList<Reduction>();
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
            var original=piecewise[b][c];if(original.identity(c) || original.stepped())continue;
            var options=new ArrayList<NativePiecewiseChannel>();
            options.add(constant(fixedIdentity(c)));
            options.add(constant(original.values()[0]));
            var packed=original.packedValues();
            if(packed!=null)options.add(new NativePiecewiseChannel(new int[0],new int[]{packed[0],(2*packed[0]+packed[3]+1)/3,(packed[0]+2*packed[3]+1)/3,packed[3]}));
            else for(int tolerance:new int[]{64,256,512})options.add(NativePiecewiseChannel.simplify(original.times(),original.values(),tolerance).normalized());
            var oldBytes=new ArrayList<Byte>();original.encode(oldBytes,palette);
            for(var option:options) {
                var bytes=new ArrayList<Byte>();option.encode(bytes,palette);int saved=oldBytes.size()-bytes.size();
                if(option.identity(c))saved=Math.max(saved,3);if(saved<=0)continue;
                double delta=0;for(int i=0;i<=64;i++)delta=Math.max(delta,Math.abs(original.evaluate(i/64d)-option.evaluate(i/64d)));
                if(delta>512d/16384)continue;
                reductions.add(new Reduction(b,c,option,saved,delta/saved));
            }
        }
        reductions.sort(Comparator.comparingDouble(Reduction::cost));
        var cheapest=reductions.subList(0,Math.min(256,reductions.size()));
        // Encoding is cheap and measuring is not: a candidate is posed over a hundred times. So see
        // first whether the slot can be reached at all, with the smallest value of every channel.
        var smallest=piecewise.clone();int[][] most=new int[bones.size()][9];
        for(var reduction:cheapest)if(reduction.saved()>most[reduction.bone()][reduction.channel()]) {
            most[reduction.bone()][reduction.channel()]=reduction.saved();set(smallest,reduction.bone(),reduction.channel(),reduction.value());
        }
        if(!withKnots(duration,smallest,false).fits(palette,capacity))return null;
        // Then take them in groups: a group within the budget is kept and the next one is larger,
        // one that is not is halved, and a single reduction that is not is left out.
        var kept=piecewise;int group=cheapest.size();double[] suspect={-1};
        for(int at=0;at<cheapest.size();) {
            var channels=kept.clone();RuntimePoseWindow candidate=null;int end=at;
            while(end<Math.min(cheapest.size(),at+group)) {
                var reduction=cheapest.get(end++);set(channels,reduction.bone(),reduction.channel(),reduction.value());
                candidate=withKnots(duration,channels.clone(),false);
                if(candidate.fits(palette,capacity))break;
            }
            var error=candidate.measureWithBoundaries(source,boundaries,suspect);
            if(error.within(.5)) {
                if(candidate.fits(palette,capacity))return new Fit(candidate,error);
                kept=candidate.piecewise;group=2*(end-at);at=end;
            } else if(end-at==1){at=end;group=1;}
            else group=(end-at)/2;
        }
        return null;
    }
    /** Replaces one channel of a copy whose bones may still be shared with the original. */
    private static void set(NativePiecewiseChannel[][] channels,int bone,int channel,NativePiecewiseChannel value) {
        channels[bone]=channels[bone].clone();channels[bone][channel]=value;
    }
    /**
     * @param suspect the time at which the last of a series of similar curves was rejected, or a
     *                negative one. It is where this one most likely fails too, so it is tried first.
     */
    private Error measureWithBoundaries(DoubleFunction<PoseSnapshot> source,List<Double> boundaries,double[] suspect) {
        if(suspect[0]>=0) {
            var error=spatialError(bones,source.apply(suspect[0]),pose(suspect[0]));
            if(!error.within(.5))return error;
        }
        var error=measure(source,1d/128,suspect);
        if(!error.within(.5))return error;
        for(double at:boundaries)error=error.worst(spatialError(bones,source.apply(at),pose(at)));
        return error;
    }
    /**
     * World-space probe and joint-gap error of one sample; joints compare both bones at the child
     * pivot. A shared rigid root preserves distances, so it is left out rather than applied to
     * every probe.
     */
    static Error spatialError(List<Bone> rig,PoseSnapshot expected,PoseSnapshot actual) {
        double position=0,joint=0;
        if(expected.root().equals(actual.root()) && isUnit(actual.root())) {
            var from=expected.rig();var to=actual.rig();
            for(int b=0;b<rig.size();b++) {
                var bone=rig.get(b);int i=from.index(bone.name(),b),j=to.index(bone.name(),b);
                int parent=bone.parent()==null?-1:from.index(bone.parent(),from.parent(i));
                int same=parent<0?-1:to.index(bone.parent(),to.parent(j));
                var error=expected.spatialError(i,parent,actual,j,same,bone.pivot(),bone.probes());
                position=Math.max(position,error.position());joint=Math.max(joint,error.joint());
            }
            return new Error(position,joint).scaled(Math.abs(actual.root().scale())/4);
        }
        for(var bone:rig) {
            for(var point:bone.probes())position=Math.max(position,expected.worldPoint(bone.name(),point).distance(actual.worldPoint(bone.name(),point)));
            if(bone.parent()!=null) {
                var a=expected.worldPoint(bone.name(),bone.pivot()).sub(expected.worldPoint(bone.parent(),bone.pivot()));
                var b=actual.worldPoint(bone.name(),bone.pivot()).sub(actual.worldPoint(bone.parent(),bone.pivot()));
                joint=Math.max(joint,a.distance(b));
            }
        }
        return new Error(position,joint);
    }
    static boolean isUnit(PoseSnapshot.Root root) {
        var q=root.rotation();double squared=q.x()*q.x()+q.y()*q.y()+q.z()*q.z()+q.w()*q.w();
        return Double.isFinite(squared) && Math.abs(squared-1)<1e-12;
    }
    /** True when the end of this window is {@code reference}, within half of the limits. */
    boolean matchesEndpoint(PoseSnapshot reference) {
        return spatialError(bones,reference,pose(duration,reference.root())).within(.5);
    }
    boolean clockStepBand(){return clockStepBand;}
    /** Validate a midpoint band against the original source at requested times,
     * including bounded clock error. No reference phase is silently moved. Null when nothing steps. */
    Fit validatedClockSteps(DoubleFunction<PoseSnapshot> source) {
        var events=new TreeSet<Double>();
        if(piecewise!=null)for(var bone:piecewise)for(var channel:bone)if(channel.stepped())for(double at:channel.steps())events.add(at);
        if(events.isEmpty())return null;
        var candidate=withKnots(duration,piecewise,true);
        var times=new TreeSet<Double>();double band=NativeOrbitClock.STEP_BAND;
        for(double at:events) {
            for(int i=-16;i<=16;i++)times.add(Math.clamp(at+i*band/8,0,1-1e-7));
            times.add(Math.max(0,at-1e-7));times.add(Math.min(1-1e-7,at+1e-7));
        }
        var actualCache=new HashMap<Double,PoseSnapshot>();
        var worst=new Error(0,0);
        for(double at:times) {
            var expected=source.apply(at);
            for(int jitter=-2;jitter<=2;jitter++) {
                var actual=actualCache.computeIfAbsent(Math.clamp(at+jitter*NativeOrbitClock.PHASE_ERROR/2,0,1-1e-7),candidate::pose);
                worst=worst.worst(spatialError(bones,expected,actual));
                if(!worst.within(7d/8))throw new UnsupportedOperationException("Clock step exceeds spatial budget");
            }
        }
        return new Fit(candidate,worst);
    }
    boolean hasPiecewise(){return piecewise!=null;}

    long start() { return start; }
    public int duration() { return duration; }
    PoseSnapshot.Root root(){return root;}
    boolean hasExpressions(){return expressions!=null;}
    /** Freeze an already validated expression at an integer commit boundary.
     * The rate becomes zero, so a held carrier cannot advance the source clock. */
    RuntimePoseWindow frozenBoundary(int offset) {
        if(expressions==null || (offset!=0 && offset!=duration))
            throw new IllegalArgumentException("Expected an expression window boundary");
        var programs=new ShaderExpression[bones.size()][9];
        for(int b=0;b<bones.size();b++)for(int c=0;c<9;c++) {
            var e=expressions[b][c];
            if(e!=null)programs[b][c]=new ShaderExpression(e.source(),e.bias(),e.gain(),e.phase()+e.rate()*offset,0).quantized();
        }
        var expected=pose(offset);
        var held=sample(bones,0,1,t->expected,programs,expressionIds);
        if(held.validated(t->expected)==null)throw new UnsupportedOperationException("Frozen expression exceeds spatial budget");
        return held;
    }
    boolean hasExpression(String bone,int channel){for(int i=0;i<bones.size();i++)if(bones.get(i).name().equals(bone))return expressions!=null && expressions[i][channel]!=null;return false;}
    /**
     * Replace eligible channels with pack-compiled expressions; the others keep sample curves.
     * The shader evaluates the programs over the whole span. The caller must validate the result;
     * it is null when no channel is eligible.
     */
    static RuntimePoseWindow expressionCandidate(List<Bone> bones,DoubleFunction<PoseSnapshot> source,
                           Map<String,ShaderExpression[]> compiled,List<String> catalog,int duration) {
        if(duration<1 || duration>MAX_EXPRESSION_TICKS)throw new IllegalArgumentException("Invalid window duration");
        var programs=new ShaderExpression[bones.size()][9];var ids=new int[bones.size()][9];boolean any=false;
        for(int b=0;b<bones.size();b++) {
            var channels=compiled.get(bones.get(b).name());if(channels==null)continue;
            for(int c=0;c<9;c++) {
                var e=channels[c];if(e==null || e.source()==null || e.gain()==0)continue;
                int id=catalog.indexOf(e.source());if(id<0)continue;
                e=e.multiply(c<3?.25:c<6?DEGREE:1).quantized();
                if(!Double.isFinite(e.bound(duration)))continue;
                programs[b][c]=e;ids[b][c]=id;any=true;
            }
        }
        return any?sample(bones,0,duration,source,programs,ids):null;
    }
    /** This window with its error, or null when that is over half of the limits. */
    Fit validated(DoubleFunction<PoseSnapshot> source) {
        var error=measure(source,PROBE_STEP,new double[1]);
        return error.within(.5)?new Fit(this,error):null;
    }

    /** Conservative model-space radius for all times, including joint probes. Cubic Bezier
     * control hulls bound every translation/scale channel; rotations preserve vector norm. */
    double modelRadiusBound() {
        if(!Double.isNaN(localCache.radius))return localCache.radius;
        double[] radii=new double[bones.size()];
        for(int i=0;i<bones.size();i++) {
            var bone=bones.get(i);
            for(Point p:bone.probes())radii[i]=Math.max(radii[i],p.distance(bone.pivot()));
        }
        // Include the parent-side joint point, even if outside its mesh probes.
        for(int i=0;i<bones.size();i++)if(rig.parent(i)>=0) {
            int parent=rig.parent(i);
            radii[parent]=Math.max(radii[parent],bones.get(i).pivot().distance(bones.get(parent).pivot()));
        }
        double result=0;
        for(int first=0;first<bones.size();first++) {
            double radius=radii[first];
            for(int i=first;i>=0;i=rig.parent(i)) {
                double translationSquared=0,scale=0;
                for(int axis=0;axis<3;axis++) {
                    double bound=channelBound(i,axis)*4;translationSquared+=bound*bound;
                    scale=Math.max(scale,channelBound(i,6+axis));
                }
                Point nextPivot=rig.parent(i)<0?Vec.ZERO:bones.get(rig.parent(i)).pivot();
                // Radius is about the current pivot. Rotations preserve that
                // radius; advance the center to the next pivot only once.
                radius=bones.get(i).pivot().distance(nextPivot)+Math.sqrt(translationSquared)+scale*radius;
            }
            result=Math.max(result,radius);
        }
        result=Math.nextUp(result)*(1+1e-12);
        localCache.radius=result;return result;
    }
    private double channelBound(int bone,int channel) {
        if(piecewise!=null)return piecewise[bone][channel].bound();
        if(expressions!=null && expressions[bone][channel]!=null)return expressions[bone][channel].bound(duration);
        return NativePiecewiseChannel.cubicBound(values[0][bone][channel],values[1][bone][channel],values[2][bone][channel],values[3][bone][channel]);
    }

    /** Reuse an immutable validated curve at a new clock origin (identical playback state only). */
    RuntimePoseWindow atStart(long start) {return at(start,root);}
    RuntimePoseWindow withRoot(PoseSnapshot.Root root) {return this.root.equals(root)?this:at(start,root);}

    /** Mirrors the shader's four-point Lagrange interpolation and fixed21 decoding. */
    public PoseSnapshot pose(double offset) {return pose(offset,root);}
    PoseSnapshot pose(double offset,PoseSnapshot.Root root) {
        if (!Double.isFinite(offset) || offset<0 || offset>duration) throw new IllegalArgumentException("Offset outside window");
        double[] w=NativePiecewiseChannel.cubicWeights(offset/duration);
        var locals=new LocalPose[bones.size()];
        for (int b=0;b<bones.size();b++) {
            double[] v=new double[9];
            for (int c=0;c<9;c++) {
                if(piecewise!=null)v[c]=piecewise[b][c].evaluate(offset/duration,clockStepBand?NativeOrbitClock.STEP_BAND:0);
                else if(expressions!=null && expressions[b][c]!=null)v[c]=expressions[b][c].evaluate(offset);
                else for(int s=0;s<4;s++) v[c]+=w[s]*values[s][b][c];
            }
            locals[b]=localPose(v,bones.get(b).pivot);
        }
        return PoseSnapshot.compose(rig,locals,root);
    }

    /** Curves measured so far: the expensive part of fitting, which only the fit budget may pay for. */
    static final java.util.concurrent.atomic.LongAdder MEASURED=new java.util.concurrent.atomic.LongAdder();
    /** Stops at the first sample over half of the limits: a rejected span cannot recover. */
    private Error measure(DoubleFunction<PoseSnapshot> source,double step,double[] rejectedAt) {
        MEASURED.increment();
        int count=(int)Math.ceil(duration/step);var error=new Error(0,0);
        for (int sample=0;sample<=count && error.within(.5);sample++) {
            double at=sample==count?duration-1e-7:duration*sample/(double)count;
            error=error.worst(spatialError(bones,source.apply(at),pose(at)));
            if(!error.within(.5))rejectedAt[0]=at;
        }
        return error;
    }

    NativePoseEncoder.Motion encode(byte[] palette) {
        var motion=localCache.motion;
        if(motion==null || !Arrays.equals(motion.palette(),palette))
            localCache.motion=motion=NativePoseEncoder.encode(values,expressions,expressionIds,piecewise,palette);
        return motion;
    }
    /** Bytes of a slot this curve needs, or {@link Integer#MAX_VALUE} when that is over {@code capacity}. */
    int encodedLength(byte[] palette,int capacity) {
        try {
            int length=encode(palette).end()+NativePoseEncoder.TRAILER_BYTES;
            return length>capacity?Integer.MAX_VALUE:length;
        } catch(UnsupportedOperationException oversized){return Integer.MAX_VALUE;}
    }
    boolean fits(byte[] palette,int capacity) {return encodedLength(palette,capacity)!=Integer.MAX_VALUE;}

    /** Fixed21 encoding of a channel's rest value: zero translation/rotation, unit scale. */
    static int fixedIdentity(int channel){return 1048576+(channel>=6?16384:0);}
    static int fixed(double value) {
        double fixed=Math.rint(value*16384)+1048576;
        if (!Double.isFinite(value)||fixed<0||fixed>=2097152) throw new FixedRange();
        return (int)fixed;
    }
    private static double decode(int fixed){return (fixed-1048576)/16384d;}
    private static void finite(Point p) {
        if(!Double.isFinite(p.x())||!Double.isFinite(p.y())||!Double.isFinite(p.z()))throw new IllegalArgumentException("Non-finite geometry");
    }
}
