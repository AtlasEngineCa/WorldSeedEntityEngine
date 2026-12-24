package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animationpack.GpuModelRenderer;
import ca.atlasengine.multipart.animationpack.RuntimePoseWindow;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;


/**
 * Replays what the delayed client clock selects from the stream and compares it with what the
 * server animated, for real models and made-up rigs across many situations: movement, animation changes,
 * crowds sharing fits, viewers coming and going, withheld acknowledgements, reverse and paused
 * playback, per-tick head tracking, motion no curve can fit, and AUTO mode.
 *
 * Every tick the pose at the playhead must equal the animated pose, and between ticks no bone
 * may jump further than it moves in the whole tick. Plays from {@link TestPack}, or from the pack
 * named by PROBE_PACK. Set PROBE_SOAK=70000 to add hour-long runs through the stream restart and the procedural clock wrap, PROBE_ONLY to filter scenarios by name, and
 * PROBE_LATE=n to also report what a viewer shows when its data arrives n ticks late.
 * The report is written to build/gpu-playback-fidelity-<shard>.txt.
 */
abstract class GpuPlaybackFidelity {
    static Object field(Object o,String name) throws Exception {
        for(Class<?> c=o.getClass();c!=null;c=c.getSuperclass())
            try {Field f=c.getDeclaredField(name);f.setAccessible(true);return f.get(o);}catch(NoSuchFieldException e){}
        throw new NoSuchFieldException(name);
    }
    static Object call(Object o,String name,Class<?>[] types,Object... args) throws Exception {
        Method m=o.getClass().getDeclaredMethod(name,types);m.setAccessible(true);return m.invoke(o,args);
    }
    interface Step {void run(int tick,Ctx ctx) throws Exception;}
    static void limitModelBytes(double bytesPerSecond) {
        ca.atlasengine.multipart.GpuSettings.setModelBytesPerSecond(bytesPerSecond);
    }
    /** The fit budget is wall-clock time in production; tests refuse fits on chosen ticks instead. */
    static void denyFits(boolean denied) throws Exception {
        var hook=Class.forName("ca.atlasengine.multipart.animationpack.RuntimePosePredictor").getDeclaredMethod("denyFits",boolean.class);
        hook.setAccessible(true);hook.invoke(null,denied || workers!=null);
    }
    /** Set to have every curve fitted by a worker instead of the tick thread. */
    static Workers workers;
    /** A worker that is done with a fit a fixed number of ticks after it was asked, so results repeat. */
    static final class Workers implements java.util.concurrent.Executor {
        final int ticksLate;final boolean failing;private int tick;long curves,observed,ran,dropped;
        private final ArrayDeque<Map.Entry<Integer,Runnable>> jobs=new ArrayDeque<>();
        /** @param failing every other fit breaks off with an error */
        Workers(int ticksLate,boolean failing){this.ticksLate=ticksLate;this.failing=failing;}
        @Override public synchronized void execute(Runnable fit){jobs.add(Map.entry(tick+ticksLate,fit));}
        void beforeTick(int tick) throws Exception {
            this.tick=tick;
            while(!jobs.isEmpty() && jobs.peek().getKey()<=tick) {
                var fit=jobs.remove().getValue();
                if(failing && ran%2==0) {
                    Object motion=field(fit,"motion");var owners=motion.getClass().getDeclaredField("frozenOwners");
                    owners.setAccessible(true);owners.set(motion,null);
                }
                ran++;
                // Nothing a fit reads may belong to the live model: that is on the tick thread.
                var thread=new Thread(fit);thread.start();thread.join();
            }
        }
        /** Fits run on this from now on, or as in the other tests when null. */
        static void install(Workers workers) throws Exception {
            var hook=Class.forName("ca.atlasengine.multipart.animationpack.RuntimePosePredictor").getDeclaredMethod("fitOn",java.util.concurrent.Executor.class);
            hook.setAccessible(true);hook.invoke(null,workers);GpuPlaybackFidelity.workers=workers;
        }
    }
    static final class Actor {
        TestFixtures.Model model;AnimationHandlerImpl handler;GpuModelRenderer renderer;String id;
        Map<Integer,PoseSnapshot> truth=new HashMap<>();int lastSequence=-1;byte[] lastKeys;int lastGeneration=-1;String lastError;Object lastStream;Map<Integer,PoseSnapshot> late=new HashMap<>();
        int since=-1,comparedAt=-1;
        /** Its bones when it was drawn this tick, read from the animation and not from what the renderer says it sent. */
        PoseSnapshot live;
        /** The animation in eighths of a tick from there on, if nothing disturbs it; kept until the clock plays that tick. */
        PoseSnapshot[] ahead;Map<Integer,PoseSnapshot[]> between=new HashMap<>();
        Object reader;Object readerFor;int publishedAt;
        void read() throws Exception {
            if(live!=null || renderer==null)return;
            if(readerFor!=handler) {
                var names=new ArrayList<String>();
                for(Object bone:(List<?>)call(field(field(renderer,"stream"),"definition"),"bones",new Class<?>[0]))names.add((String)call(bone,"name",new Class<?>[0]));
                reader=Class.forName("ca.atlasengine.multipart.animationpack.RuntimePosePredictor").getConstructor(GenericModelImpl.class,AnimationHandlerImpl.class,Collection.class).newInstance(model,handler,names);
                readerFor=handler;
            }
            live=(PoseSnapshot)call(reader,"observed",new Class<?>[0]);
            ahead=new PoseSnapshot[9];for(int q=0;q<=8;q++)ahead[q]=(PoseSnapshot)call(reader,"sample",new Class<?>[]{double.class},q/8d);
        }
    }
    /** Everything the engine and the server complain about while a scenario runs. */
    static final class Complaints extends java.util.logging.Handler implements AutoCloseable {
        private final java.util.logging.Logger root=java.util.logging.Logger.getLogger("");
        private final Map<String,Integer> seen=new LinkedHashMap<>();
        Complaints() {
            setLevel(java.util.logging.Level.WARNING);root.addHandler(this);
            MinecraftServer.getExceptionManager().setExceptionHandler(failure->add("uncaught",failure));
        }
        private synchronized void add(String text,Throwable failure) {
            for(var cause=failure;cause!=null;cause=cause.getCause())text+=" | "+cause;
            seen.merge(text.replaceAll("\\s+"," ").replaceAll("-?\\d+(\\.\\d+)?(E-?\\d+)?","#"),1,Integer::sum);
        }
        @Override public void publish(java.util.logging.LogRecord record) {
            if(record.getLevel().intValue()>=java.util.logging.Level.WARNING.intValue())add(record.getLevel()+" "+record.getMessage(),record.getThrown());
        }
        @Override public void flush() {}
        @Override public void close() {root.removeHandler(this);}
        synchronized Map<String,Integer> seen(){return new LinkedHashMap<>(seen);}
    }
    /** A model on the GPU that nothing is compared of for longer than this has stopped: a new stream needs seven ticks. */
    static final int QUIET=12;
    static final class Ctx {
        net.minestom.server.instance.Instance instance;List<Actor> actors=new ArrayList<>();
        List<Wire> wires=new ArrayList<>();
        TestFixtures.Model model;AnimationHandlerImpl handler; // first actor
        Actor spawn(String id,float scale,String clip,RenderMode mode) throws Exception {
            var a=new Actor();a.id=id;a.model=new TestFixtures.Model(id);a.model.setRenderMode(mode);
            a.model.init(instance,new Pos(0,1,0),scale);a.handler=new AnimationHandlerImpl(a.model);if(clip!=null)a.handler.playRepeat(clip);
            var driver=GenericModelImpl.class.getDeclaredField("renderDriver");driver.setAccessible(true);
            a.renderer=(GpuModelRenderer)driver.get(a.model);actors.add(a);
            a.model.beforeDraw=()->{try{a.read();}catch(Exception failure){throw new RuntimeException(failure);}};
            for(var w:wires)a.model.addViewer(w.viewer);
            if(model==null){model=a.model;handler=a.handler;}
            return a;
        }
    }
    static double poseError(PoseSnapshot a,PoseSnapshot b,String[] worst) {
        double max=0;
        for(String bone:a.boneNames()) {
            var x=a.local(bone);var y=b.local(bone);
            double d=x.translation().distance(y.translation())+x.rotation().distance(y.rotation())/40+x.scale().distance(y.scale())/2;
            if(d>max){max=d;worst[0]=bone;}
        }
        return max;
    }
    /** Half of the position and joint limits, which every published curve is validated against. */
    static boolean withinFitBudget(Object runtime,PoseSnapshot expected,PoseSnapshot played) throws Exception {
        var spatialError=RuntimePoseWindow.class.getDeclaredMethod("spatialError",List.class,PoseSnapshot.class,PoseSnapshot.class);spatialError.setAccessible(true);
        var error=(RuntimePoseWindow.Error)spatialError.invoke(null,call(field(runtime,"definition"),"bones",new Class<?>[0]),expected,played.withRoot(expected.root()));
        return error.position()<=RuntimePoseWindow.POSITION_LIMIT/2 && error.joint()<=RuntimePoseWindow.JOINT_LIMIT/2;
    }
    static double rootError(PoseSnapshot a,PoseSnapshot b) {
        var x=a.root();var y=b.root();
        double dot=Math.abs(x.rotation().x()*y.rotation().x()+x.rotation().y()*y.rotation().y()+x.rotation().z()*y.rotation().z()+x.rotation().w()*y.rotation().w());
        return x.position().distance(y.position())+Math.abs(x.scale()-y.scale())+(1-Math.min(1,dot))*4;
    }
    static String scenario(String name,String id,float scale,String clip,int ticks,Step step) throws Exception {
        return scenario(name,RenderMode.GPU_ONLY,c->c.spawn(id,scale,clip,RenderMode.GPU_ONLY),ticks,step);
    }
    interface Setup {void run(Ctx c) throws Exception;}
    static String scenario(String name,RenderMode mode,Setup setup,int ticks,Step step) throws Exception {
        Path out=System.getenv("PROBE_PACK")!=null?Path.of(System.getenv("PROBE_PACK")):name.startsWith("maps ")?TestPack.mapResident():TestPack.inline();
        // With a byte limit the client is sent longer, coarser curves: close to the animation, not equal to it.
        boolean byteLimited=name.startsWith("byte limit");
        // This clip has keys between ticks, where a foot strikes and turns back: judge its tail instead.
        boolean keysBetweenTicks=name.startsWith("running");
        MinecraftServer.init();var complaints=new Complaints();int possible=0,quiet=0,held=0,notAnimated=0,unread=0;double maxOff=0;var ctx=new Ctx();StringBuilder log=new StringBuilder();Map<String,long[]> dirty=new TreeMap<>();
        long slowestTick=0,warmNanos=0;int slowestAt=0,lateTicks=0;int snaps=0,badPose=0,badRoot=0,noStream=0,errors=0,compared=0,restarts=0,cpuTicks=0;double maxPose=0,maxRoot=0;
        long started=System.nanoTime();var tails=new LinkedHashMap<Object,Tail>();
        try {
            TestFixtures.loadModels(out.resolve("assets"),"model_mappings.json");
            ModelEngine.loadRenderPack(out.resolve("render-pack.json"));
            ctx.instance=TestFixtures.loadedInstance();
            var first=new Wire(ctx.instance,"probe0");ctx.wires.add(first);
            limitModelBytes(byteLimited?4000:0);
            var fitCounters=Class.forName("ca.atlasengine.multipart.animationpack.RuntimePosePredictor").getDeclaredMethod("fitCounters");
            fitCounters.setAccessible(true);fitCounters.invoke(null); // Start this scenario's count at zero.
            long setupStarted=System.nanoTime();
            setup.run(ctx);
            if(ctx.actors.size()>50)log.append(String.format("   SETUP %d models spawned and shown in %.0f ms%n",ctx.actors.size(),(System.nanoTime()-setupStarted)/1e6));
            if(ctx.actors.size()>50) {
                var fc=ca.atlasengine.multipart.ModelLoader.class.getDeclaredField("frameCache");fc.setAccessible(true);
                var cf=ca.atlasengine.multipart.ModelLoader.class.getDeclaredField("cachedFrames");cf.setAccessible(true);
                log.append("   FRAMECACHE curves="+((Map<?,?>)fc.get(null)).size()+" frames="+cf.get(null)+"\n");
            }
            // PROBE_LATE=n: also score what a client shows when its data arrives n ticks late (network jitter).
            int lateBy=Integer.parseInt(System.getenv().getOrDefault("PROBE_LATE","0"));double[] late=new double[6];
            for(int i=0;i<ticks;i++) {
                ctx.instance.setWorldAge(i+1);
                denyFits(false);
                if(System.getenv("PROBE_HEAP")!=null && i==Integer.parseInt(System.getenv().getOrDefault("PROBE_HEAP_TICK","40"))) {
                    System.gc();
                    log.append(String.format("   HEAP at tick %d: %.0f MB live with %d models%n",i,(Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory())/1e6,ctx.actors.size()));
                    new ProcessBuilder("jcmd",Long.toString(ProcessHandle.current().pid()),"GC.class_histogram").redirectErrorStream(true)
                            .redirectOutput(new java.io.File(System.getenv("PROBE_HEAP"))).start().waitFor();
                }
                if(workers!=null)workers.beforeTick(i);
                for(var a:ctx.actors)a.live=null;
                step.run(i,ctx);
                long tickStarted=System.nanoTime();
                MinecraftServer.getSchedulerManager().processTick();
                for(var w:ctx.wires)w.tick();
                MinecraftServer.getSchedulerManager().processTickEnd();
                long tickNanos=System.nanoTime()-tickStarted;
                if(tickNanos>slowestTick){slowestTick=tickNanos;slowestAt=i;}
                if(i>=ticks/2)warmNanos+=tickNanos;
                if(tickNanos>50_000_000L)lateTicks++;
                for(var w:ctx.wires)w.tick();
                // What clients show: item displays other than the carriers are a model's bones, drawn on the CPU.
                var carriers=new HashSet<Integer>();
                for(var a:ctx.actors)if(a.renderer!=null)carriers.add(((net.minestom.server.entity.Entity)call(field(a.renderer,"display"),"entity",new Class<?>[0])).getEntityId());
                for(var w:ctx.wires) {
                    long bones=w.rendered.entrySet().stream().filter(e->Wire.draws(e.getValue()) && !carriers.contains(e.getKey())).count();
                    if(bones>0 && cpuTicks++<4)log.append("   tick ").append(i).append(" a client shows ").append(bones).append(" bone displays\n");
                }
                int index=-1;
                for(var a:new ArrayList<>(ctx.actors)) {
                    index++;
                    String error=(String)field(a.handler,"lastTickError");
                    if(error!=null && !error.equals(a.lastError)){errors++;a.lastError=error;if(errors<=4)log.append("   tick ").append(i).append(" #").append(index).append(" ERROR ").append(error).append('\n');}
                    if(a.renderer==null)continue;
                    // Nobody sees it, or there is nothing to see.
                    if(a.model.getViewers().isEmpty() || a.model.getGlobalScale()==0){a.since=-1;continue;}
                    possible++;if(a.since<0)a.since=i;
                    int still=i-Math.max(a.since,a.comparedAt);
                    if(still==QUIET+1)log.append("   QUIET #").append(index).append(" from tick ").append(i-still).append('\n');
                    quiet=Math.max(quiet,still);
                    Object runtime=field(a.renderer,"stream");Object stream=runtime==null?null:field(runtime,"nativeStream");
                    if(stream==null){noStream++;continue;}
                    if(workers!=null){if("observed".equals(field(runtime,"lastNativeSource")))workers.observed++;else workers.curves++;}
                    int sequence=(int)call(stream,"sequence",new Class<?>[0]);
                    if(sequence<a.lastSequence || stream!=a.lastStream && a.lastStream!=null && sequence<=3){a.truth.clear();a.between.clear();restarts++;if(restarts<=5)log.append("   tick ").append(i).append(" #").append(index).append(" restart ").append(a.lastSequence).append("->").append(sequence).append('\n');}
                    a.lastStream=stream;
                    if((System.getenv("PROBE_DIRTY")!=null || byteLimited) && i>=ticks/2) {
                        byte[] keys=(byte[])call(stream,"rootTrackImage",new Class<?>[0]);int gen=(int)field(stream,"generation");
                        long[] d=dirty.computeIfAbsent(a.id,k->new long[4]);d[0]++;
                        boolean rootDirty=a.lastKeys!=null && !Arrays.equals(a.lastKeys,keys),curveDirty=a.lastGeneration>=0 && gen!=a.lastGeneration;
                        if(rootDirty)d[1]++;if(curveDirty)d[2]++;if(rootDirty||curveDirty)d[3]++;
                        a.lastKeys=keys;a.lastGeneration=gen;
                    }
                    if(sequence==a.lastSequence) {
                        // Nothing published this tick: for as long as that lasts, a client shows the last pose sent.
                        if(sequence<4 || a.live==null || i<a.publishedAt+4)continue;
                        var shown=((PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},(double)sequence)).withRoot(a.live.root());
                        String[] worst={""};double pe=poseError(shown,a.live,worst);held++;a.comparedAt=i;maxPose=Math.max(maxPose,pe);
                        if(pe>.05 && !withinFitBudget(runtime,a.live,shown) && ++badPose<=4)log.append(String.format("   tick %d #%d seq %d held pose error %.3f at %s%n",i,index,sequence,pe,worst[0]));
                        continue;
                    }
                    a.lastSequence=sequence;a.publishedAt=i;
                    if(a.live!=null) {
                        String[] worst={""};double off=poseError((PoseSnapshot)call(stream,"committed",new Class<?>[0]),a.live,worst);maxOff=Math.max(maxOff,off);
                        if(off>1e-3 && ++notAnimated<=4)log.append(String.format("   tick %d #%d seq %d is not the animation: %.4f at %s (%s)%n",i,index,sequence,off,worst[0],field(runtime,"lastNativeSource")));
                    } else unread++;
                    a.truth.put(sequence,(PoseSnapshot)call(stream,"committed",new Class<?>[0]));a.truth.remove(sequence-40);
                    if(a.live!=null)a.between.put(sequence,a.ahead);else a.between.remove(sequence);
                    a.between.remove(sequence-40);
                    int playing=sequence-3;var expected=a.truth.get(playing);
                    if(expected==null || playing<4)continue;
                    var played=(PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},(double)playing);
                    if(lateBy>0) {
                        a.late.put(playing+lateBy,(PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},(double)(playing+lateBy)));
                        PoseSnapshot stale=a.late.remove(playing);
                        if(stale!=null && i>=ticks/4) {
                            double lp=poseError(stale,expected,new String[]{""}),lr=rootError(stale,expected);
                            late[0]++;late[1]=Math.max(late[1],lp);late[2]+=lp>.05?1:0;late[3]=Math.max(late[3],lr);late[4]+=lr>.05?1:0;late[5]+=lp;
                        }
                    }
                    String[] worst={""};double pe=poseError(played,expected,worst),re=rootError(played,expected);compared++;a.comparedAt=i;
                    maxPose=Math.max(maxPose,pe);maxRoot=Math.max(maxRoot,re);
                    // Curves are fitted to a world-space budget: a small bone may turn further than .05 inside it.
                    if(pe>.05 && !withinFitBudget(runtime,expected,played)){if(++badPose<=4){var x=played.local(worst[0]);var y=expected.local(worst[0]);
                        log.append(String.format("   tick %d #%d seq %d pose error %.3f at %s (%s) dT=%.4f dR=%.4f dS=%.4f%n",i,index,playing,pe,worst[0],field(runtime,"lastNativeSource"),
                            x.translation().distance(y.translation()),x.rotation().distance(y.rotation()),x.scale().distance(y.scale())));}}
                    var next=a.truth.get(playing+1);
                    if(next!=null && System.getenv("PROBE_TRACE")!=null && expected.boneNames().contains(System.getenv("PROBE_TRACE"))) {
                        String tb=System.getenv("PROBE_TRACE");StringBuilder row=new StringBuilder(String.format("   TRACE seq %d %-9s true %.2f->%.2f gpu:",playing,field(runtime,"lastNativeSource"),expected.local(tb).rotation().x(),next.local(tb).rotation().x()));
                        row.insert(0,"   t="+i+" #"+index);
                        for(int q=0;q<=8;q+=1){var lp=((PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},playing+q/8.0)).local(tb);row.append(String.format(" %.2f/%.3f",lp.rotation().x(),lp.translation().y()));}
                        StringBuilder w=new StringBuilder();
                        for(Object entry:(Collection<?>)field(stream,"windows")){Object win=call(entry,"window",new Class<?>[0]);w.append(" [").append(call(win,"start",new Class<?>[0])).append("+").append(call(win,"duration",new Class<?>[0])).append("]");}
                        log.append(row).append("  |").append(w).append('\n');
                    }
                    var previous=a.truth.get(playing-1);var after=a.truth.get(playing+2);
                    if(next!=null && previous!=null && after!=null && i>=40)tails.computeIfAbsent(a.model,k->new Tail()).follow(stream,runtime,playing,previous,expected,next,after);
                    if(next!=null) {
                        PoseSnapshot before=played;var between=a.between.get(playing);
                        for(int q=1;q<=8;q++) {
                            var at=(PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},playing+q/8.0);
                            // Two valid curves may meet with a step inside that budget.
                            // A bone may turn back between two ticks, or its clip may step: then the animation itself moves like this.
                            boolean animated=between!=null && withinFitBudget(runtime,between[q-1],before) && withinFitBudget(runtime,q==8?next:between[q],at);
                            if(!keysBetweenTicks && !animated && !withinFitBudget(runtime,before,at))for(String bone:expected.boneNames()) {
                                var x=before.local(bone);var y=at.local(bone);var e0=expected.local(bone);var e1=next.local(bone);
                                double moved=x.translation().distance(y.translation())+x.rotation().distance(y.rotation())/40;
                                double whole=e0.translation().distance(e1.translation())+e0.rotation().distance(e1.rotation())/40;
                                if(moved>.5*whole+.03){snaps++;if(snaps<=4)log.append(String.format("   tick %d #%d clock %.3f SNAP %s step=%.3f tickDelta=%.3f (%s)%n",i,index,playing+q/8.0,bone,moved,whole,field(runtime,"lastNativeSource")));}
                            }
                            double rs=before.root().position().distance(at.root().position()),rw=expected.root().position().distance(next.root().position());
                            if(rs>.5*rw+.02){snaps++;if(snaps<=4)log.append(String.format("   tick %d #%d clock %.3f ROOT SNAP step=%.3f tickDelta=%.3f%n",i,index,playing+q/8.0,rs,rw));}
                            before=at;
                        }
                    }
                    if(re>.02){if(++badRoot<=4)log.append(String.format("   tick %d #%d seq %d root error %.3f (%s)%n",i,index,playing,re,field(runtime,"lastNativeSource")));}
                }
            }
            if(lateBy>0 && late[0]>0)log.append(String.format("   LATE by %d ticks: pose off by >0.05 on %.1f%% of model-ticks (mean %.3f, worst %.2f); position off by >0.05 blocks on %.1f%% (worst %.2f)%n",
                    lateBy,100*late[2]/late[0],late[5]/late[0],late[1],100*late[4]/late[0],late[3]));
            if(ctx.actors.size()>50) {
                var counters=Class.forName("ca.atlasengine.multipart.animationpack.RuntimePosePredictor").getDeclaredMethod("fitCounters");counters.setAccessible(true);
                long[] c=(long[])counters.invoke(null);
                log.append(String.format("   LOOKAHEAD requests: %d unshareable, %d from the crowd cache, %d fitted, %d refused for budget%n",c[0],c[1],c[2]-c[3],c[3]));
                // Identical models in one phase must be served by one fit, not one each.
                if(name.startsWith("identical crowd") && c[1]<8*(c[0]+c[2]-c[3]))log.append("   THREW identical models do not share their curve fits\n");
            }
            if(byteLimited)for(var e:dirty.entrySet()) {
                double curves=100.0*e.getValue()[2]/e.getValue()[0];
                if(curves>30)log.append(String.format("   THREW a byte-limited model sent a new curve on %.0f%% of ticks%n",curves));
                if(maxPose>1.5)log.append(String.format("   THREW a byte-limited curve strays %.2f from the animation%n",maxPose));
            }
            for(var e:dirty.entrySet())log.append(String.format("   DIRTY %-28s map changed on %.0f%% of ticks (root keys %.0f%%, curves %.0f%%)%n",e.getKey(),100.0*e.getValue()[3]/e.getValue()[0],100.0*e.getValue()[1]/e.getValue()[0],100.0*e.getValue()[2]/e.getValue()[0]));
        } catch(Throwable failure) {
            log.append("   THREW ").append(failure).append('\n');
            for(var e:failure.getStackTrace()){if(e.getClassName().contains("atlasengine")){log.append("      at ").append(e).append('\n');}}
            if(failure.getCause()!=null)log.append("   cause ").append(failure.getCause()).append('\n');
        } finally {
            limitModelBytes(0);if(workers!=null){workers.dropped+=workers.jobs.size();workers.jobs.clear();}
            for(var a:ctx.actors)try{a.handler.destroy();a.model.destroy();}catch(Throwable ignored){}
            ModelEngine.clearRenderPack();MinecraftServer.stopCleanly();complaints.close();
        }
        complaints.seen().forEach((text,times)->log.append("   LOGGED ").append(times).append("x ").append(text).append('\n'));
        if(keysBetweenTicks)for(var t:tails.values())if(t.worstSeam>.04)log.append(String.format("   THREW the tail jumps by %.3f blocks%n",t.worstSeam));
        for(var t:tails.values())if(t.bone!=null && !name.contains("crowd"))log.append(String.format(
                "   TAIL jumps %.4f worst; off by %.4f worst, %.4f on average; twitch per tick %.4f worst, %.4f on average, %.4f of it between two curves (blocks)%n",
                t.jump,t.worst,t.sum/t.samples,t.worstTwitch,t.twitch/t.samples*8,t.worstSeam)).append(t.seams);
        for(var w:ctx.wires)log.append(String.format("   HASH %016x%n",w.mapHash));
        return String.format("%-34s snaps=%d compared=%d held=%d possible=%d quiet=%d logged=%d notAnimated=%d (%.5f) unread=%d badPose=%d badRoot=%d maxPose=%.3f maxRoot=%.3f errors=%d noStream=%d cpuTicks=%d restarts=%d slowestTick=%.0fms@%d late=%d warmAvg=%.2fms  %.1fs%n%s",
                name,snaps,compared,held,possible,quiet,complaints.seen().entrySet().stream().filter(e->!meant(name,e.getKey())).mapToInt(Map.Entry::getValue).sum(),notAnimated,maxOff,unread,badPose,badRoot,maxPose,maxRoot,errors,noStream,cpuTicks,restarts,slowestTick/1e6,slowestAt,lateTicks,warmNanos/1e6/Math.max(1,ticks-ticks/2),(System.nanoTime()-started)/1e9,log);
    }
    /** What a scenario is there to provoke. */
    private static boolean meant(String scenario,String logged) {
        return scenario.startsWith("texture state the pack lacks") && logged.contains("is not in the GPU pack")
                || workers!=null && workers.failing && logged.contains("fitting a curve failed");
    }
    /** Follows the end of a tail, where the errors of a whole chain of joints add up, between ticks too. */
    static final class Tail {
        /** The last joint of the tails there are: the large rig, and the hound and the shroud. */
        private static final Set<String> TAILS=Set.of(SyntheticRigs.TAIL_TIP,"tail2");
        net.minestom.server.coordinate.Point pivot;String bone;boolean looked;
        final StringBuilder seams=new StringBuilder();double jump,worst,sum,worstTwitch,twitch,worstSeam;int samples;net.minestom.server.coordinate.Point last;
        void follow(Object stream,Object runtime,int playing,PoseSnapshot... ticks) throws Exception {
            if(!looked) {
                looked=true;
                for(Object b:(List<?>)call(field(runtime,"definition"),"bones",new Class<?>[0]))
                    if(TAILS.contains((String)call(b,"name",new Class<?>[0]))){bone=(String)call(b,"name",new Class<?>[0]);pivot=(net.minestom.server.coordinate.Point)call(b,"pivot",new Class<?>[0]);}
            }
            if(bone==null)return;
            var p=new net.minestom.server.coordinate.Point[4];for(int k=0;k<4;k++)p[k]=ticks[k].worldPoint(bone,pivot);
            // What the client shows an instant before this tick and on it: a real jump, not a fast move.
            var before=((PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},playing-1e-6)).worldPoint(bone,pivot);
            var on=((PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},(double)playing)).worldPoint(bone,pivot);
            jump=Math.max(jump,before.distance(on));
            for(int q=0;q<8;q++) {
                double t=q/8d;var shown=((PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},playing+t)).worldPoint(bone,pivot);
                // A smooth curve through what the server animated.
                var truth=p[1].mul(2).add(p[2].sub(p[0]).mul(t)).add(p[0].mul(2).sub(p[1].mul(5)).add(p[2].mul(4)).sub(p[3]).mul(t*t))
                        .add(p[1].mul(3).sub(p[0]).sub(p[2].mul(3)).add(p[3]).mul(t*t*t)).mul(.5);
                var error=shown.sub(truth);double off=error.distance(net.minestom.server.coordinate.Vec.ZERO);
                worst=Math.max(worst,off);sum+=off;samples++;
                if(last!=null){double step=error.distance(last);if(System.getenv("PROBE_SEAMS")!=null && step>.02)seams.append(String.format("   SEAM seq %d+%d/8 %s step %.4f off %.4f%n",playing,q,field(runtime,"lastNativeSource"),step,off));worstTwitch=Math.max(worstTwitch,step);twitch+=step;if(q==0)worstSeam=Math.max(worstSeam,step);}
                last=error;
            }
        }
    }
    /** A flyer on a bobbing ellipse, pitched along its path, that glides for a second once a round. */
    static Step ellipse(String glide,String flap) {
        java.util.function.IntFunction<Pos> at=t->{double a=t*2*Math.PI*3/660;return new Pos(Math.cos(a)*20,12.5+Math.sin(a*2)*1.8,Math.sin(a)*17);};
        return (t,c)->{
            var here=at.apply(t);var step=at.apply(t+1).sub(here);
            c.model.setPosition(here);
            c.model.setGlobalRotation(Math.toDegrees(Math.atan2(-step.x(),step.z())),-.6*Math.toDegrees(Math.atan2(step.y(),Math.hypot(step.x(),step.z()))));
            if(t%160==110)c.handler.playRepeat(glide,8);
            if(t%160==134)c.handler.playRepeat(flap,8);
        };
    }
    static Step circle(double radius,double speed) {
        return (t,c)->{double a=t*speed/radius;c.model.setPosition(new Pos(Math.cos(a)*radius,1+Math.sin(a*3)*.5,Math.sin(a)*radius));
            c.model.setGlobalRotation(-Math.toDegrees(Math.atan2(-Math.sin(a),Math.cos(a))));};
    }
    static Step both(Step a,Step b){return (t,c)->{a.run(t,c);b.run(t,c);};}

    /** The scenarios are dealt out to {@link #SHARDS} classes, which run in JVMs of their own. */
    static final int SHARDS=4;
    static void theDelayedClockPlaysWhatWasAnimated(int shard) throws Exception {
        String only=System.getenv().getOrDefault("PROBE_ONLY","");
        theDelayedClockPlaysWhatWasAnimated(String.valueOf(shard),shard,SHARDS,name->only.isEmpty() || name.contains(only));
    }
    static void theDelayedClockPlaysWhatWasAnimated(String title,int shard,int shards,java.util.function.Predicate<String> wanted) throws Exception {
        var file=Path.of("build/gpu-playback-fidelity-"+title+".txt");int position=0;
        TestPack.inline();
        var report=new StringBuilder();
        // B is small, common and in a folder. L has the bones, the tail and the split maps that no model in the
        // repository has, and P the animation by expressions that never starts over.
        String B=TestPack.TICKTICK,G=TestPack.GOLEM,L=SyntheticRigs.LARGE,P=SyntheticRigs.WALKER;
        record S(String name,String id,float scale,String clip,int ticks,Step step){}
        Step none=(t,c)->{};
        var list=new ArrayList<S>();
        list.add(new S("steady ticktick",B,1,"walk",300,none));
        list.add(new S("steady procedural",P,1,"walk",300,none));
        list.add(new S("steady golem",G,2,"walk",300,none));
        list.add(new S("steady large fly",L,1,"fly",300,none));
        list.add(new S("steady boss idle",L,3,"idle",300,none));
        list.add(new S("circle ticktick",B,1,"walk",400,circle(8,.07)));
        list.add(new S("circle procedural",P,1,"walk",400,circle(8,.07)));
        list.add(new S("circle golem",G,2,"walk",400,circle(23,-.1)));
        list.add(new S("ellipse flight",L,1.25f,"fly",500,ellipse("glide","fly")));
        for(String clip:new String[]{"idle","stand","walk","hover","glide","sleep"})
            list.add(new S("large clip "+clip,L,1.35f,clip,200,none));
        for(String clip:new String[]{"strike","flinch","cast","roar"})
            list.add(new S("large move "+clip,L,1.35f,"idle",200,(t,c)->{if(t==60)c.handler.playOnce(clip,6,null);}));
        list.add(new S("running large",L,1.35f,"run",300,circle(26,.3)));
        list.add(new S("circle large",L,1,"fly",400,circle(26,.4)));
        list.add(new S("golem attack every 40",G,2,"walk",400,both(circle(23,-.1),(t,c)->{if(t%40==20)c.handler.playOnce("attack");})));
        list.add(new S("golem attack stopped early",G,2,"walk",400,both(circle(23,-.1),(t,c)->{
            if(t%60==20)c.handler.playOnce("attack",5,null);if(t%60==32)c.handler.stopOnce(t/60%2==0?6:0);if(t%120==23)c.handler.stopOnce(4);})));
        list.add(new S("golem repeat changed during attack",G,2,"walk",400,both(circle(23,-.1),(t,c)->{
            if(t%80==20)c.handler.playOnce("attack",5,null);if(t%80==30)c.handler.playRepeat(t/80%2==0?"idle_extended":"walk",8);
            if(t%160==45)c.handler.stopOnce(6);if(t%160==48)c.handler.playRepeat("walk",8);})));
        list.add(new S("boss moves interrupt each other",L,3,"idle",500,(t,c)->{c.model.setGlobalRotation(t*.5);
            String[] moves={"roar","cast","strike"};
            if(t%45==10)c.handler.playOnce(moves[t/45%3],5,null);if(t%45==13 && t/45%4==1)c.handler.playOnce(moves[(t/45+1)%3],5,null);
            if(t%90==30)c.handler.playOnce(moves[t/45%3],5,null);if(t%135==36)c.handler.stopOnce(3);
            if(t%90==50)c.handler.playRepeat(t/90%2==0?"stand":"idle",8);}));
        list.add(new S("boss moves every 120",L,3,"idle",500,(t,c)->{c.model.setGlobalRotation(t*.5);
            if(t%120==60)c.handler.playOnce(new String[]{"roar","cast","strike"}[t/120%3]);}));
        // Every bone turns on three axes: the size of a slot has to follow the animations, not only the number of bones.
        for(String busy:List.of(SyntheticRigs.BUSY_SMALL,SyntheticRigs.BUSY_MEDIUM,SyntheticRigs.BUSY_BIG))
            list.add(new S("maps "+busy+" changes clip",busy,1,"wave",300,both(circle(8,.07),(t,c)->{if(t%50==0 && t>0)c.handler.playRepeat(t%100==50?"thrash":"wave",6);})));
        // The demo's models, from a pack that keeps mesh and texture in the maps: every clip each of them has.
        for(String creature:TestPack.CREATURES) {
            var clips=TestPack.clips(creature);var names=List.copyOf(clips.keySet());
            list.add(new S("maps "+creature+" plays every clip",creature+".bbmodel",1,names.getFirst(),names.size()*45,both(circle(8,.07),(t,c)->{
                if(t==0 || t%45!=0)return;
                String clip=names.get(t/45);if(clips.get(clip))c.handler.playRepeat(clip,6);else c.handler.playOnce(clip,5,null);})));
        }
        for(String boss:List.of("gravewarden","boilermaw")) {
            var moves=TestPack.clips(boss).entrySet().stream().filter(clip->!clip.getValue()).map(Map.Entry::getKey).toList();
            list.add(new S("maps "+boss+" moves interrupt each other",boss+".bbmodel",3,"idle",500,(t,c)->{c.model.setGlobalRotation(t*.5);
                if(t%45==10)c.handler.playOnce(moves.get(t/45%moves.size()),5,null);if(t%45==13 && t/45%4==1)c.handler.playOnce(moves.get((t/45+1)%moves.size()),5,null);
                if(t%135==36)c.handler.stopOnce(3);if(t%90==50)c.handler.playRepeat(t/90%2==0?"walk":"idle",8);}));
        }
        list.add(new S("maps marrowhound runs",TestPack.HOUND,1,"run",300,circle(26,.3)));
        list.add(new S("maps hootvalve flies",TestPack.OWL,1,"walk",500,ellipse("idle","walk")));
        list.add(new S("maps large flight",L,1.25f,"fly",500,ellipse("glide","fly")));
        list.add(new S("maps large moves every 60",L,3,"idle",300,(t,c)->{c.model.setGlobalRotation(t*.5);
            if(t%60==30)c.handler.playOnce(new String[]{"roar","cast","strike","flinch"}[t/60%4],5,null);}));
        list.add(new S("viewer leaves and returns",G,2,"walk",300,both(circle(23,-.1),(t,c)->{
            if(t==80)c.model.removeViewer(c.wires.get(0).viewer);if(t==140)c.model.addViewer(c.wires.get(0).viewer);})));
        list.add(new S("second viewer joins late",L,1,"fly",300,both(circle(26,.4),(t,c)->{
            if(t==100){var w=new Wire(c.instance,"probe1");c.wires.add(w);c.model.addViewer(w.viewer);}})));
        list.add(new S("acks withheld 60..120",G,2,"walk",300,both(circle(23,-.1),(t,c)->{
            if(t==60)c.wires.get(0).acknowledge=false;if(t==120)c.wires.get(0).acknowledgePending();})));
        list.add(new S("acks withheld forever",P,1,"walk",400,both(circle(8,.07),(t,c)->{if(t==60)c.wires.get(0).acknowledge=false;})));
        list.add(new S("clip switch every 50",L,1,"fly",400,(t,c)->{
            if(t%100==50)c.handler.playRepeat("idle");if(t%100==0 && t>0)c.handler.playRepeat("fly");}));
        list.add(new S("teleport far",B,1,"walk",300,(t,c)->{if(t==0)c.instance.loadChunk(18,0).join();if(t==100)c.model.setPosition(new Pos(300,1,0));if(t==200)c.model.setPosition(new Pos(0,1,0));}));
        int soak=Integer.parseInt(System.getenv().getOrDefault("PROBE_SOAK","0"));
        if(soak>0) {
            list.add(new S("soak golem",G,2,"walk",soak,circle(23,-.1)));
            list.add(new S("soak ticktick",B,1,"walk",soak,circle(8,.07)));
            list.add(new S("soak procedural",P,1,"walk",soak,circle(8,.07)));
            list.add(new S("soak large",L,1,"fly",soak,circle(26,.4)));
        }
        for(var s:list)if(wanted.test(s.name()) && position++%shards==shard) {
            report.append(scenario(s.name(),s.id(),s.scale(),s.clip(),s.ticks(),s.step()));
            Files.writeString(file,report.toString());
        }
        record M(String name,RenderMode mode,Setup setup,int ticks,Step step){}
        var D=ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.class;
        var multi=new ArrayList<M>();
        Step ring=(t,c)->{int n=c.actors.size();for(int k=0;k<n;k++){double r=10+k%3*4,a=2*Math.PI*k/n+t*.07/r;
            c.actors.get(k).model.setPosition(new Pos(Math.cos(a)*r,1,Math.sin(a)*r));c.actors.get(k).model.setGlobalRotation(Math.toDegrees(a));}};
        multi.add(new M("crowd 12 ticktick same phase",RenderMode.GPU_ONLY,c->{for(int k=0;k<12;k++)c.spawn(B,1,"walk",RenderMode.GPU_ONLY);},300,ring));
        multi.add(new M("crowd golems staggered spawn",RenderMode.GPU_ONLY,c->{c.spawn(G,2,"walk",RenderMode.GPU_ONLY);},300,both(ring,(t,c)->{if(t>0 && t<=35 && t%5==0)c.spawn(G,t%10==0?2:1,"walk",RenderMode.GPU_ONLY);})));
        multi.add(new M("crowd large staggered",RenderMode.GPU_ONLY,c->{c.spawn(L,1,"fly",RenderMode.GPU_ONLY);},300,both(ring,(t,c)->{if(t>0 && t<=49 && t%7==0)c.spawn(L,1,"fly",RenderMode.GPU_ONLY);})));
        multi.add(new M("golems: one attacks, others walk",RenderMode.GPU_ONLY,c->{for(int k=0;k<4;k++)c.spawn(G,2,"walk",RenderMode.GPU_ONLY);},400,both(ring,(t,c)->{if(t%10==0)c.actors.get(t/10%4).handler.playOnce("attack");})));
        multi.add(new M("reverse and pause",RenderMode.GPU_ONLY,c->{c.spawn(G,2,"walk",RenderMode.GPU_ONLY);c.spawn(L,1,"fly",RenderMode.GPU_ONLY);c.spawn(B,1,"walk",RenderMode.GPU_ONLY);c.spawn(P,1,"walk",RenderMode.GPU_ONLY);},400,(t,c)->{
            String[] clips={"walk","fly","walk","walk"};
            for(int k=0;k<4;k++){var an=c.actors.get(k).handler.getAnimation(clips[k]);
                if(t==80)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.BACKWARD);
                if(t==160)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.PAUSE);
                if(t==240)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.FORWARD);}}));
        // The fit budget is wall-clock time; spend it by hand so these ticks always go without.
        Step noBudget=(t,c)->denyFits(true);
        multi.add(new M("resume from pause without fit budget",RenderMode.GPU_ONLY,c->{c.spawn(G,2,"walk",RenderMode.GPU_ONLY);c.spawn(L,1,"fly",RenderMode.GPU_ONLY);c.spawn(B,1,"walk",RenderMode.GPU_ONLY);c.spawn(P,1,"walk",RenderMode.GPU_ONLY);},400,(t,c)->{
            String[] clips={"walk","fly","walk","walk"};
            for(int k=0;k<4;k++){var an=c.actors.get(k).handler.getAnimation(clips[k]);
                if(t==80)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.BACKWARD);
                if(t==160)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.PAUSE);
                if(t==240)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.FORWARD);}
            if(t>=78 && t<=84 || t>=158 && t<=164 || t>=238 && t<=246 || t%50==7)noBudget.run(t,c);}));
        for(int pattern=1;pattern<=6;pattern++) {
            final int bits=pattern;
            multi.add(new M("pause and resume, fits denied pattern "+pattern,RenderMode.GPU_ONLY,c->{c.spawn(P,1,"walk",RenderMode.GPU_ONLY);c.spawn(G,2,"walk",RenderMode.GPU_ONLY);c.spawn(B,1,"walk",RenderMode.GPU_ONLY);},330,(t,c)->{
                for(int k=0;k<3;k++){var an=c.actors.get(k).handler.getAnimation("walk");
                    if(t==80)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.BACKWARD);
                    if(t==160)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.PAUSE);
                    if(t==240)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.FORWARD);}
                // Deny on a few ticks around each change, in every combination of the next three.
                for(int base:new int[]{80,160,240})for(int d=0;d<3;d++)if(t==base+d && (bits&(1<<d))!=0)noBudget.run(t,c);}));
        }
        multi.add(new M("crowd with a starved fit budget",RenderMode.GPU_ONLY,c->{for(int k=0;k<6;k++)c.spawn(G,2,"walk",RenderMode.GPU_ONLY);for(int k=0;k<6;k++)c.spawn(B,1,"walk",RenderMode.GPU_ONLY);},300,both(ring,(t,c)->{
            if(t%3!=0)noBudget.run(t,c);if(t%40==20)c.actors.get(t/40%6).handler.playOnce("attack");})));
        multi.add(new M("procedural pause and resume",RenderMode.GPU_ONLY,c->{c.spawn(P,1,"walk",RenderMode.GPU_ONLY);},400,(t,c)->{
            var an=c.handler.getAnimation("walk");
            if(t==80)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.BACKWARD);
            if(t==160)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.PAUSE);
            if(t==240)an.setDirection(ca.atlasengine.multipart.animations.AnimationHandler.AnimationDirection.FORWARD);}));
        multi.add(new M("stop then restart clip",RenderMode.GPU_ONLY,c->{for(String id:List.of(G,B,P))c.spawn(id,id.equals(G)?2:1,"walk",RenderMode.GPU_ONLY);},400,(t,c)->{
            if(t==100)for(var a:c.actors)a.handler.stopRepeat("walk");
            if(t==200)for(var a:c.actors)a.handler.playRepeat("walk");}));
        multi.add(new M("blend between clips",RenderMode.GPU_ONLY,c->{c.spawn(L,1,"fly",RenderMode.GPU_ONLY);},400,(t,c)->{
            if(t%100==50)c.handler.playRepeat("idle",10);if(t%100==0 && t>0)c.handler.playRepeat("fly",10);}));
        multi.add(new M("scale change and glow",RenderMode.GPU_ONLY,c->{c.spawn(G,2,"walk",RenderMode.GPU_ONLY);},300,(t,c)->{
            if(t==100)c.model.setGlobalScale(1f);if(t==150)c.model.setGlowing(new net.minestom.server.color.Color(255,0,0));if(t==200)c.model.setGlobalScale(2f);}));
        multi.add(new M("no animation at all, moving",RenderMode.GPU_ONLY,c->{c.spawn(G,2,null,RenderMode.GPU_ONLY);},300,circle(23,-.1)));
        multi.add(new M("spin fast",RenderMode.GPU_ONLY,c->{c.spawn(L,3,"idle",RenderMode.GPU_ONLY);},300,(t,c)->c.model.setGlobalRotation(t*25)));
        multi.add(new M("fast mover 1.5 b/t",RenderMode.GPU_ONLY,c->{c.spawn(L,1,"fly",RenderMode.GPU_ONLY);},300,(t,c)->{if(t==0)for(int x=-2;x<=2;x++)for(int z=-2;z<=2;z++)c.instance.loadChunk(x,z).join();circle(26,1.5).run(t,c);}));
        multi.add(new M("destroy while viewed, respawn",RenderMode.GPU_ONLY,c->{c.spawn(G,2,"walk",RenderMode.GPU_ONLY);},300,(t,c)->{
            if(t==100){var a=c.actors.remove(0);a.handler.destroy();a.model.destroy();}if(t==110)c.spawn(G,2,"walk",RenderMode.GPU_ONLY);}));
        // A viewer whose client has not confirmed the model yet already gets its map updates, so the
        // carrier has to move for them with everyone else's.
        multi.add(new M("carrier moves while a viewer joins",RenderMode.GPU_ONLY,c->c.spawn(B,1,"walk",RenderMode.GPU_ONLY),200,(t,c)->{
            if(t==0)c.instance.loadChunk(18,0).join();
            if(t==60){var w=new Wire(c.instance,"probe1");w.acknowledge=false;c.wires.add(w);c.model.addViewer(w.viewer);}
            if(t==80)c.model.setPosition(new Pos(300,1,0));
            if(t==90) {
                Object runtime=field(c.actors.get(0).renderer,"stream");
                int joining=((Map<?,?>)field(runtime,"gpuJoins")).size();
                var carrier=(net.minestom.server.entity.Entity)call(field(runtime,"display"),"entity",new Class<?>[0]);
                var seen=c.wires.get(0).positions.get(carrier.getEntityId());var joiner=c.wires.get(1).positions.get(carrier.getEntityId());
                if(joining!=1 || !c.wires.get(1).spawned.contains(carrier.getEntityId()))throw new AssertionError("The second viewer should still be joining, with the carrier spawned");
                if(seen==null || Math.abs(seen.x()-300)>20 || joiner==null || joiner.distance(seen)>1e-6)throw new AssertionError("Carrier at "+seen+" for the viewer, at "+joiner+" for the one joining");
            }
            if(t==120)c.wires.get(1).acknowledgePending();
        }));
        // Every situation that used to hand a model to its bone displays.
        for(var mode:List.of(RenderMode.AUTO,RenderMode.GPU_ONLY)) {
            multi.add(new M("a viewer 10000 blocks away, "+mode,mode,c->c.spawn(G,2,"walk",mode),200,both(circle(23,-.1),(t,c)->{
                if(t==60){var w=new Wire(c.instance,"far");c.instance.loadChunk(625,0).join();w.viewer.teleport(new Pos(10000,1,0)).join();c.wires.add(w);c.model.addViewer(w.viewer);}})));
            multi.add(new M("texture state the pack lacks, "+mode,mode,c->c.spawn(G,2,"walk",mode),200,(t,c)->{if(t==60)c.model.setState("burning");if(t==120)c.model.setState("normal");}));
            multi.add(new M("shrinks to nothing and back, "+mode,mode,c->c.spawn(G,2,"walk",mode),250,(t,c)->{
                if(t>=60 && t<80)c.model.setGlobalScale(2f*(79-t)/20);if(t==120)c.model.setGlobalScale(2f);if(t==180)c.model.setGlobalScale(0f);if(t==190)c.model.setGlobalScale(1f);
                if(t==79+8 && c.wires.get(0).visible()!=0)throw new AssertionError("Still visible at scale zero");}));
            multi.add(new M("joins while animations are interrupted, "+mode,mode,c->c.spawn(G,2,"walk",mode),300,(t,c)->{
                if(t%20==10)c.handler.playOnce("attack",5,null);if(t%20==14)c.handler.playOnce("attack",3,null);if(t%60==40)c.handler.playRepeat(t%120==40?"idle_extended":"walk",8);
                if(t%25==12 && c.wires.size()<8){var w=new Wire(c.instance,"join"+t);c.wires.add(w);c.model.addViewer(w.viewer);}}));
            multi.add(new M("animation handler replaced, "+mode,mode,c->c.spawn(G,2,"walk",mode),260,both(circle(23,-.1),(t,c)->{
                if(t==80)c.handler.destroy();
                if(t==160){var a=c.actors.get(0);a.handler=c.handler=new AnimationHandlerImpl(a.model);a.handler.playRepeat("walk");
                    a.renderer=(GpuModelRenderer)a.model.getRenderDriver();a.lastStream=null;a.lastSequence=-1;a.truth.clear();}})));
        }
        multi.add(new M("AUTO steady golem",RenderMode.AUTO,c->{c.spawn(G,2,"walk",RenderMode.AUTO);},300,circle(23,-.1)));
        multi.add(new M("AUTO golem and boss attack mix",RenderMode.AUTO,c->{c.spawn(G,2,"walk",RenderMode.AUTO);c.spawn(L,3,"idle",RenderMode.AUTO);},500,(t,c)->{
            if(t%40==20)c.actors.get(0).handler.playOnce("attack");if(t%120==60)c.actors.get(1).handler.playOnce("cast");}));
        multi.add(new M("head tracking every tick x20",RenderMode.GPU_ONLY,c->{for(int k=0;k<20;k++)c.spawn(B,1,"walk",RenderMode.GPU_ONLY);},400,both(ring,(t,c)->{
            for(int k=0;k<c.actors.size();k++)c.actors.get(k).model.setHeadRotation("head",Math.sin(t*.13+k)*60);})));
        multi.add(new M("head tracking + large crowd",RenderMode.GPU_ONLY,c->{for(int k=0;k<10;k++)c.spawn(B,1,"walk",RenderMode.GPU_ONLY);for(int k=0;k<10;k++)c.spawn(L,1,"fly",RenderMode.GPU_ONLY);},400,both(ring,(t,c)->{
            for(int k=0;k<10;k++)c.actors.get(k).model.setHeadRotation("head",Math.sin(t*.13+k)*60);})));
        String spike="{\"loop\":true,\"animation_length\":0.5,\"bones\":{\"body\":{\"rotation\":{\"0.0\":[0,0,0],\"0.05\":[0,170,0],\"0.1\":[0,-170,0],\"0.15\":[90,0,170],\"0.2\":[0,0,0],\"0.5\":[0,0,0]},\"position\":{\"0.0\":[0,0,0],\"0.05\":[0,60,0],\"0.1\":[0,-60,40],\"0.5\":[0,0,0]}}}}";
        multi.add(new M("unfittable spikes",RenderMode.GPU_ONLY,c->{c.spawn(G,2,null,RenderMode.GPU_ONLY);c.handler.registerAnimation("spike",com.google.gson.JsonParser.parseString(spike),100);c.handler.playRepeat("spike");},300,circle(23,-.1)));
        multi.add(new M("unfittable spikes AUTO",RenderMode.AUTO,c->{c.spawn(G,2,null,RenderMode.AUTO);c.handler.registerAnimation("spike",com.google.gson.JsonParser.parseString(spike),100);c.handler.playRepeat("spike");},300,circle(23,-.1)));
        multi.add(new M("byte limit on a fast animation",RenderMode.GPU_ONLY,c->{
            for(int k=0;k<3;k++)c.spawn(L,1,"fly",RenderMode.GPU_ONLY);c.spawn(G,2,"walk",RenderMode.GPU_ONLY);},400,both(ring,(t,c)->{
            if(t%120==60)c.actors.get(0).handler.playOnce("cast");})));
        multi.add(new M("identical crowd of 60 large",RenderMode.GPU_ONLY,c->{
            for(int k=0;k<60;k++)c.spawn(L,1,"fly",RenderMode.GPU_ONLY);},120,ring));
        multi.add(new M("identical crowd of 60 golems",RenderMode.GPU_ONLY,c->{
            for(int k=0;k<60;k++)c.spawn(G,2,"walk",RenderMode.GPU_ONLY);},120,ring));
        if(System.getenv("PROBE_CROWD")!=null)multi.add(new M("crowd 250 large",RenderMode.GPU_ONLY,c->{
            for(int k=0;k<250;k++)c.spawn(L,1,"fly",RenderMode.GPU_ONLY);},300,ring));
        multi.add(new M("maps crowd of every creature, a viewer joins",RenderMode.GPU_ONLY,c->{
            for(int k=0;k<4;k++)for(String creature:TestPack.CREATURES)c.spawn(creature+".bbmodel",1,k%2==0?"walk":"idle",RenderMode.GPU_ONLY);},200,both(ring,(t,c)->{
            if(t==80){var w=new Wire(c.instance,"probe1");c.wires.add(w);for(var a:c.actors)a.model.addViewer(w.viewer);}})));
        multi.add(new M("join storm 143 models",RenderMode.GPU_ONLY,c->{
            for(int k=0;k<90;k++)c.spawn(B,1,"walk",RenderMode.GPU_ONLY);
            for(int k=0;k<12;k++)c.spawn(G,2,"walk",RenderMode.GPU_ONLY);
            for(int k=0;k<41;k++)c.spawn(L,1,"fly",RenderMode.GPU_ONLY);},60,ring));
        int demoTicks=Integer.parseInt(System.getenv().getOrDefault("PROBE_DEMO","0"));
        if(demoTicks>0)multi.add(new M("benchmark scene",RenderMode.GPU_ONLY,c->{
            for(int k=0;k<90;k++)c.spawn(B,1,"walk",RenderMode.GPU_ONLY);
            for(int k=0;k<12;k++)c.spawn(G,2,"walk",RenderMode.GPU_ONLY);
            for(int k=0;k<40;k++)c.spawn(L,1,"fly",RenderMode.GPU_ONLY);
            c.spawn(L,3,"idle",RenderMode.GPU_ONLY);},demoTicks,(t,c)->{
            // The 143 models of docs/performance.md: three rings of small ones, a golem ring, two bobbing rings of flyers and a boss.
            for(int k=0;k<142;k++){
                double r,h,sp,bob,yawOffset=0;int n,i;
                if(k<20){r=8;h=0;sp=.07;bob=0;n=20;i=k;}else if(k<50){r=12;h=0;sp=-.07;bob=0;n=30;i=k-20;}else if(k<90){r=16;h=0;sp=.07;bob=0;n=40;i=k-50;}
                else if(k<102){r=23;h=0;sp=-.1;bob=0;n=12;i=k-90;yawOffset=180;}
                else if(k<122){r=26;h=12;sp=.4;bob=3;n=20;i=k-102;}else{r=34;h=20;sp=-.45;bob=4;n=20;i=k-122;}
                double phase=2*Math.PI*i/n,a=phase+t*sp/r,dir=Math.signum(sp);
                c.actors.get(k).model.setPosition(new Pos(Math.cos(a)*r,1+h+Math.sin(a*3+phase)*bob,Math.sin(a)*r));
                c.actors.get(k).model.setGlobalRotation(-Math.toDegrees(Math.atan2(-Math.sin(a)*dir,Math.cos(a)*dir))+yawOffset);}
            c.actors.get(142).model.setGlobalRotation(t*.5);
            if(t%10==0)c.actors.get(90+t/10%12).handler.playOnce("attack");
            if(t%120==0 && t>0)c.actors.get(142).handler.playOnce(new String[]{"roar","cast","strike"}[t/120%3]);}));
        // A fighting mob: it stands on a chunk-section boundary, hops, snaps its facing and interrupts its own attacks.
        Step hops=(t,c)->{double y=64+(t%50<12?Math.sin(t%50/12.0*Math.PI)*1.2:0);c.model.setPosition(new Pos(8+t*.05,y,8));};
        Step snaps=(t,c)->c.model.setGlobalRotation(Math.sin(t*.5)*70+(t/17%2==0?0:120));
        Step fights=(t,c)->{if(t%45==10)c.handler.playOnce("attack",5,null);if(t%45==13 && t/45%2==1)c.handler.playOnce("attack",5,null);
            if(t%90==30)c.handler.stopOnce(3);if(t%90==50)c.handler.playRepeat(t/90%2==0?"idle_extended":"walk",8);};
        Step flashes=(t,c)->{if(t%60==25)c.model.setState("hit");if(t%60==29)c.model.setState("normal");};
        Step summons=(t,c)->{if(t%100==40){var a=c.spawn(B,1,"walk",RenderMode.AUTO);a.model.setPosition(new Pos(10,64,9));}
            if(t%100==90 && c.actors.size()>1){var a=c.actors.remove(c.actors.size()-1);a.handler.destroy();a.model.destroy();}};
        Setup fighter=c->c.spawn(G,2,"walk",RenderMode.AUTO);
        // Facing the viewer from the north: the yaw hovers around the +-180 wrap, like any mob that tracks a player.
        Step wraps=(t,c)->{double yaw=180+Math.sin(t*.3)*5;if(yaw>180)yaw-=360;c.model.setGlobalRotation(yaw);c.model.setPosition(new Pos(8,64,8));};
        multi.add(new M("fighter yaw wraps",RenderMode.AUTO,fighter,300,wraps));
        multi.add(new M("fighter yaw wraps GPU_ONLY",RenderMode.GPU_ONLY,c->c.spawn(G,2,"walk",RenderMode.GPU_ONLY),300,wraps));
        // What ModelEntity does for a mob whose facing changes a little every tick.
        Step jitter=(t,c)->{float yaw=(float)(Math.sin(t*.7)*3);boolean changed=c.model.getGlobalRotation()!=yaw;
            c.model.setGlobalRotation(yaw,0);c.model.setPosition(new Pos(8,1,8,yaw,0));if(changed && c.model.isGlobalRotationInTransform())c.model.draw();};
        Step jitterNoDraw=(t,c)->{float yaw=(float)(Math.sin(t*.7)*3);c.model.setGlobalRotation(yaw,0);c.model.setPosition(new Pos(8,1,8,yaw,0));};
        multi.add(new M("fighter facing jitters",RenderMode.AUTO,fighter,300,jitter));
        multi.add(new M("fighter facing jitters, no draw",RenderMode.AUTO,fighter,300,jitterNoDraw));
        multi.add(new M("fighter hops",RenderMode.AUTO,fighter,300,hops));
        multi.add(new M("fighter snaps facing",RenderMode.AUTO,fighter,300,snaps));
        multi.add(new M("fighter interrupts attacks",RenderMode.AUTO,fighter,300,fights));
        multi.add(new M("fighter hit flashes",RenderMode.AUTO,fighter,300,flashes));
        multi.add(new M("fighter summons",RenderMode.AUTO,fighter,300,summons));
        multi.add(new M("fighter everything",RenderMode.AUTO,fighter,400,both(both(hops,snaps),both(both(fights,flashes),summons))));
        if(System.getenv("PROBE_MODEL")!=null) {
            // Another project's PROBE_PACK: PROBE_MODEL fights with PROBE_CLIPS (idle,walk,attack...), PROBE_MINION spawns beside it.
            String pm=System.getenv("PROBE_MODEL"),minion=System.getenv("PROBE_MINION");String[] pc=System.getenv("PROBE_CLIPS").split(",");
            Step fight=(t,c)->{var h=c.handler;int n=pc.length-2;
                if(t%37==10)h.playOnce(pc[2+t/37%n],5,null);if(t%37==16 && t/37%3==1)h.playOnce(pc[2+(t/37+1)%n],5,null);
                if(t%74==30)h.stopOnce(t/74%2==0?3:6);if(t%20==0)h.playRepeat(pc[t/20%2],8);
                if(t%60==25)c.model.setState("hit");if(t%60==29)c.model.setState("normal");};
            Step minions=(t,c)->{if(minion==null)return;if(t%100==40){var a=c.spawn(minion,1,null,RenderMode.AUTO);a.model.setPosition(new Pos(10,64,9));}
                if(t%100==90 && c.actors.size()>1){var a=c.actors.remove(c.actors.size()-1);a.handler.destroy();a.model.destroy();}};
            multi.clear();
            multi.add(new M("probe idle",RenderMode.AUTO,c->c.spawn(pm,1,pc[0],RenderMode.AUTO),300,hops));
            multi.add(new M("probe fight",RenderMode.AUTO,c->c.spawn(pm,1,pc[0],RenderMode.AUTO),600,both(both(hops,snaps),fight)));
            multi.add(new M("probe fight with minions",RenderMode.AUTO,c->c.spawn(pm,1,pc[0],RenderMode.AUTO),600,both(both(hops,snaps),both(fight,minions))));
        }
        for(var m:multi)if(wanted.test(m.name()) && position++%shards==shard) {
            report.append(scenario(m.name(),m.mode(),m.setup(),m.ticks(),m.step()));
            Files.writeString(file,report.toString());
        }
        var failures=new ArrayList<String>();
        for(String line:report.toString().split("\n")) {
            if(line.startsWith(" "))continue;
            boolean limited=line.startsWith("byte limit");
            if(!limited && !line.contains(" badPose=0 ") || !line.contains(" badRoot=0 ") || !line.contains(" errors=0 ") || !line.contains(" logged=0 ") || !line.contains(" notAnimated=0 ") || !line.contains(" unread=0 ")
                    || Integer.parseInt(line.replaceAll(".* quiet=(\\d+) .*","$1"))>QUIET || !line.contains(" cpuTicks=0 ")
                    || !limited && !line.contains(" snaps=0 "))failures.add(line);
        }
        org.junit.jupiter.api.Assertions.assertTrue(failures.isEmpty() && !report.toString().contains("THREW"),"See "+file+":\n"+String.join("\n",failures));
    }
}
class GpuPlaybackFidelity1Test {@Test void theDelayedClockPlaysWhatWasAnimated() throws Exception {GpuPlaybackFidelity.theDelayedClockPlaysWhatWasAnimated(0);}}
class GpuPlaybackFidelity2Test {@Test void theDelayedClockPlaysWhatWasAnimated() throws Exception {GpuPlaybackFidelity.theDelayedClockPlaysWhatWasAnimated(1);}}
class GpuPlaybackFidelity3Test {@Test void theDelayedClockPlaysWhatWasAnimated() throws Exception {GpuPlaybackFidelity.theDelayedClockPlaysWhatWasAnimated(2);}}
class GpuPlaybackFidelity4Test {@Test void theDelayedClockPlaysWhatWasAnimated() throws Exception {GpuPlaybackFidelity.theDelayedClockPlaysWhatWasAnimated(3);}}
