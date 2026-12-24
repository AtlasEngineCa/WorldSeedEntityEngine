package ca.atlasengine.multipart.performance;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.event.player.PlayerPacketOutEvent;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import net.minestom.server.network.packet.server.play.MapDataPacket;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animationpack.GpuModelRenderer;
import ca.atlasengine.multipart.animationpack.RuntimePoseWindow;
import ca.atlasengine.multipart.animationpack.VanillaDisplayClock;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;

import java.nio.file.Path;
import java.util.*;

import static ca.atlasengine.multipart.performance.GpuPlaybackFidelity.call;
import static ca.atlasengine.multipart.performance.GpuPlaybackFidelity.field;

/**
 * What a client shows while nothing arrives from the server and afterwards. One viewer gets every packet in time; for the
 * other the packets of a gap are held back and arrive together, or the server itself does not tick. Each client has the
 * vanilla display clock, fed with the packets it was sent, and draws the pose that the shader selects from the map it has.
 */
final class GapPlayback {
    private GapPlayback() {}
    /** Frames drawn in each tick. */
    static final int FRAMES=4;
    /** Minestom repeats the ticks of a stall this long at once, and drops those of a longer one (minestom.max-tick-catch-up). */
    static final int CATCH_UP=5;
    enum Kind {NETWORK,SERVER}
    interface Drive {void run(int tick,TestFixtures.Model model,AnimationHandlerImpl handler) throws Exception;}
    record Scene(String name,String id,float scale,String clip,boolean maps,Drive drive){}
    private record Frame(double clock,PoseSnapshot pose,boolean visible){}

    /** Everything measured over the gaps of one run; distances in blocks, times in ticks. */
    static final class Report {
        int gaps,gapFrames,hiddenFrames,backwards;
        /** From the last tick that arrived until nothing moves any more, in ticks; the gap's length when it kept moving. */
        double movedLeast=1e9,movedSum,movedMost;
        /** Of the farthest point of the model from where a client without the gap shows it. */
        double worst,sum,rootWorst,poseWorst;
        /** The mean of that over the 40 ticks after the gap. */
        double afterSum;int afterFrames;
        /** Ticks for which the map has motion ahead of the last committed tick when a gap begins, 99 for a loop that repeats itself. */
        double curvesAhead;
        /** What the viewer without a gap was sent for this model in all: updates of the carrier, map packets and their pixels. */
        int serverTicks,carrierUpdates,maps;long mapPixels;
        /** Largest movement between two frames once data is back, and what a client without the gap has at most. */
        double jump,normalStep;
        /** Until the model is back within 5 cm of a client without the gap. */
        double recoveredWorst;
        /** Of the clock: ticks ahead of the last committed tick, and ticks behind it once it runs evenly again. */
        double lead;
        /** After a stall: until the clock is within a tick of three behind again. */
        double evenWorst;
        /** The same distances for a display entity for each bone: a tick of interpolation, then it stands still. */
        double cpuWorst,cpuSum;int cpuFrames;
        /** Error at this many ticks into the gap, summed over the gaps: GPU, then bone displays. */
        final TreeMap<Integer,double[]> at=new TreeMap<>();
        @Override public String toString() {
            var line=new StringBuilder(String.format("curves %.1f t ahead  moves on %.1f least, %.1f mean, %.1f most  err mean %.3f worst %.3f (root %.3f, bones %.3f)  after %.3f  jump %.3f (normal %.3f)  settled after %.1f t  hidden %.1f%%  back %d  lead %.1f, even after %.1f t | bone displays: mean %.3f worst %.3f |",
                    curvesAhead/gaps,movedLeast,movedSum/gaps,movedMost,sum/Math.max(1,gapFrames),worst,rootWorst,poseWorst,afterSum/Math.max(1,afterFrames),jump,normalStep,recoveredWorst,100d*hiddenFrames/Math.max(1,gapFrames),backwards,lead,evenWorst,cpuSum/Math.max(1,cpuFrames),cpuWorst));
            line.append(String.format(" per tick: %.3f carrier updates, %.3f maps, %.0f pixels |",carrierUpdates/(double)serverTicks,maps/(double)serverTicks,mapPixels/(double)serverTicks));
            at.forEach((tick,e)->line.append(String.format(" +%d: %.3f/%.3f",tick,e[0]/e[2],e[1]/e[2])));
            return line.toString();
        }
    }
    private static double distance(List<?> bones,PoseSnapshot a,PoseSnapshot b) throws Exception {
        var error=RuntimePoseWindow.class.getDeclaredMethod("spatialError",List.class,PoseSnapshot.class,PoseSnapshot.class);error.setAccessible(true);
        // Equal unit roots take a shortcut that reports quarter blocks scaled alike; both are blocks.
        return ((RuntimePoseWindow.Error)error.invoke(null,bones,a,b)).position();
    }
    /** The shader draws nothing for a clock whose tick, the next and the one before all have no root key. */
    private static boolean rootKnown(Object stream,double clock) throws Exception {
        int whole=(int)Math.floor(clock);Object analytic=field(stream,"analyticRoot");
        if(analytic!=null && whole>=(int)call(analytic,"t0",new Class<?>[0]))return true;
        for(int key=whole-1;key<=whole+1;key++)if((boolean)call(stream,"hasRootKey",new Class<?>[]{int.class},key))return true;
        return false;
    }
    private static Object stream(GpuModelRenderer renderer) throws Exception {return field(field(renderer,"stream"),"nativeStream");}
    private static Frame draw(VanillaDisplayClock clock,Object stream,double partial) throws Exception {
        double at=Math.max(0,clock.draw(partial,(int)call(stream,"sequence",new Class<?>[0])));
        return new Frame(at,(PoseSnapshot)call(stream,"pose",new Class<?>[]{double.class},at),rootKnown(stream,at));
    }

    static Report play(Scene scene,Kind kind,int length,int gaps) throws Exception {
        Path out=scene.maps()?TestPack.mapResident():TestPack.inline();
        MinecraftServer.init();TestFixtures.Model model=null;AnimationHandlerImpl handler=null;var report=new Report();
        try {
            TestFixtures.loadModels(out.resolve("assets"),"model_mappings.json");
            ModelEngine.loadRenderPack(out.resolve("render-pack.json"));
            var instance=TestFixtures.loadedInstance();
            for(int x=-3;x<=3;x++)for(int z=-3;z<=3;z++)instance.loadChunk(x,z).join();
            model=new TestFixtures.Model(scene.id());model.setRenderMode(RenderMode.GPU_ONLY);
            model.init(instance,new Pos(0,1,0),scene.scale());handler=new AnimationHandlerImpl(model);
            if(scene.clip()!=null)handler.playRepeat(scene.clip());
            var driver=GenericModelImpl.class.getDeclaredField("renderDriver");driver.setAccessible(true);
            var renderer=(GpuModelRenderer)driver.get(model);
            int[] time={0};
            // An engine without a clock of its own on the carrier has nothing to set.
            try {var nanos=field(renderer,"display").getClass().getDeclaredField("nanos");nanos.setAccessible(true);
                nanos.set(field(renderer,"display"),(java.util.function.LongSupplier)()->time[0]*50_000_000L);} catch(NoSuchFieldException none){}
            int carrier=((net.minestom.server.entity.Entity)call(field(renderer,"display"),"entity",new Class<?>[0])).getEntityId();
            var bones=(List<?>)call(field(field(renderer,"stream"),"definition"),"bones",new Class<?>[0]);
            var steady=new Wire(instance,"steady");var gapped=new Wire(instance,"gapped");
            var held=new ArrayList<EntityMetaDataPacket>();boolean[] holding={false};
            var steadyClock=new VanillaDisplayClock();var gappedClock=new VanillaDisplayClock();
            MinecraftServer.getGlobalEventHandler().addListener(PlayerPacketOutEvent.class,event->{
                if(event.getPacket() instanceof MapDataPacket map && map.colorContent()!=null && event.getPlayer()==steady.viewer) {
                    report.maps++;report.mapPixels+=map.colorContent().data().length;
                }
                if(!(event.getPacket() instanceof EntityMetaDataPacket meta) || meta.entityId()!=carrier)return;
                if(event.getPlayer()==steady.viewer){steadyClock.receive(meta);report.carrierUpdates++;}
                else if(holding[0])held.add(meta);else gappedClock.receive(meta);
            });
            model.addViewer(steady.viewer);model.addViewer(gapped.viewer);
            int server=0,period=length+75,wall=0,ends=60+gaps*period;
            var truth=new HashMap<Integer,PoseSnapshot>();var ahead=new ArrayDeque<Frame>();
            Frame lastGapped=null,lastSteady=null;PoseSnapshot cpuHeld=null;double moved=0,settled=0,even=0;
            for(;wall<ends;wall++) {
                time[0]=wall;
                int gap=(wall-60)/period,into=wall<60?-1:(wall-60)%period-(gap*7)%25;
                boolean inGap=into>=0 && into<length,back=into==length;
                int ticks=kind==Kind.NETWORK?1:inGap?0:back && length<=CATCH_UP?length+1:1;
                if(into==0) {
                    // The clock of a client that hears nothing does not depend on the server: play the gap at once,
                    // from the map as it is now.
                    var map=stream(renderer);var loop=field(map,"boneLoop");
                    double end=0;for(Object entry:(Collection<?>)field(map,"windows"))end=Math.max(end,(int)call(entry,"end",new Class<?>[0]));
                    report.curvesAhead+=loop!=null && (int)call(loop,"stop",new Class<?>[0])==0?99:Math.max(0,end-(int)call(map,"sequence",new Class<?>[0]));
                    holding[0]=true;gapped.acknowledge=false;cpuHeld=null;moved=0;settled=0;even=0;
                    for(int i=0;i<length;i++) {
                        gappedClock.tick();
                        for(int f=1;f<=FRAMES;f++)ahead.add(draw(gappedClock,map,f/(double)FRAMES));
                    }
                }
                for(int i=0;i<ticks;i++) {
                    scene.drive().run(server,model,handler);instance.setWorldAge(++server);report.serverTicks++;
                    MinecraftServer.getSchedulerManager().processTick();
                    steady.tick();gapped.tick();
                    MinecraftServer.getSchedulerManager().processTickEnd();
                    steady.tick();gapped.tick();
                }
                if(back) {
                    holding[0]=false;gapped.acknowledgePending();held.forEach(gappedClock::receive);held.clear();
                }
                var stream=stream(renderer);int sequence=(int)call(stream,"sequence",new Class<?>[0]);
                truth.put(sequence,(PoseSnapshot)call(stream,"committed",new Class<?>[0]));truth.remove(sequence-60);
                if(into==0)cpuHeld=truth.get(kind==Kind.NETWORK?sequence-1:sequence);
                // A stalled server's other client hears nothing either.
                steadyClock.tick();if(!inGap)gappedClock.tick();
                for(int f=1;f<=FRAMES;f++) {
                    double partial=f/(double)FRAMES;
                    var reference=draw(steadyClock,stream,partial);var shown=inGap?ahead.remove():draw(gappedClock,stream,partial);
                    if(into<0 || into>length+40){lastGapped=shown;lastSteady=reference;continue;}
                    double off=distance(bones,reference.pose(),shown.pose()),step=lastGapped==null?0:distance(bones,lastGapped.pose(),shown.pose());
                    if(lastGapped!=null && shown.clock()<lastGapped.clock()-1e-3)report.backwards++;
                    if(lastSteady!=null && kind==Kind.NETWORK)report.normalStep=Math.max(report.normalStep,distance(bones,lastSteady.pose(),reference.pose()));
                    if(inGap) {
                        report.gapFrames++;if(!shown.visible())report.hiddenFrames++;
                        if(step>1e-4)moved=into+partial;
                        report.sum+=off;report.worst=Math.max(report.worst,off);
                        report.rootWorst=Math.max(report.rootWorst,reference.pose().root().position().distance(shown.pose().root().position()));
                        report.poseWorst=Math.max(report.poseWorst,distance(bones,reference.pose().withRoot(shown.pose().root()),shown.pose()));
                    } else {
                        if(Math.abs(sequence+partial-3-shown.clock())>1)even=into-length+partial;
                        report.afterSum+=off;report.afterFrames++;
                        report.jump=Math.max(report.jump,step);
                        if(off>.05)settled=into-length+partial;
                    }
                    report.lead=Math.max(report.lead,shown.clock()-sequence);
                    // A display for each bone reaches the last pose it was sent within a tick.
                    var from=truth.get(sequence-1);var to=truth.get(sequence);
                    if(kind==Kind.NETWORK && inGap && cpuHeld!=null && from!=null) {
                        double cpu=distance(bones,f==FRAMES?to:from,cpuHeld);
                        report.cpuSum+=cpu;report.cpuFrames++;report.cpuWorst=Math.max(report.cpuWorst,cpu);
                        if(f==FRAMES && List.of(2,4,6,10,16,20,30,40,60,100).contains(into+1)) {
                            var e=report.at.computeIfAbsent(into+1,k->new double[3]);e[0]+=off;e[1]+=cpu;e[2]++;
                        }
                    }
                    lastGapped=shown;lastSteady=reference;
                }
                if(into==length-1){report.gaps++;report.movedLeast=Math.min(report.movedLeast,moved);report.movedSum+=moved;report.movedMost=Math.max(report.movedMost,moved);}
                if(into==length+40)report.recoveredWorst=Math.max(report.recoveredWorst,settled);
                if(into==length+40)report.evenWorst=Math.max(report.evenWorst,even);
            }
        } finally {
            if(handler!=null)handler.destroy();if(model!=null)model.destroy();
            ModelEngine.clearRenderPack();MinecraftServer.stopCleanly();
        }
        return report;
    }

    // ---- Scenes ----
    static Pos circleAt(double t,double radius,double speed) {
        double a=t*speed/radius;return new Pos(Math.cos(a)*radius,1,Math.sin(a)*radius);
    }
    private static Drive along(java.util.function.DoubleFunction<Point> path) {
        return (t,m,h)->{
            var here=path.apply(t);var step=path.apply(t+1).sub(here);m.setPosition(Pos.fromPoint(here));
            if(step.x()!=0 || step.z()!=0)m.setGlobalRotation(Math.toDegrees(Math.atan2(-step.x(),step.z())));
        };
    }
    /** A mob that picks a new direction every 15 ticks and stands still at times. */
    private static Drive wander(double speed) {
        var random=new Random(4);var at=new double[]{0,0,0,speed};
        return (t,m,h)->{
            if(t%15==0){at[2]=random.nextDouble()*2*Math.PI;at[3]=random.nextInt(4)==0?0:speed;
                if(Math.hypot(at[0],at[1])>30)at[2]=Math.atan2(-at[1],-at[0]);}
            at[0]+=Math.cos(at[2])*at[3];at[1]+=Math.sin(at[2])*at[3];
            m.setPosition(new Pos(at[0],1,at[1]));m.setGlobalRotation(Math.toDegrees(Math.atan2(-Math.cos(at[2]),Math.sin(at[2]))));
        };
    }
    /** Every looping clip of the demo's models, played on the spot. */
    static List<Scene> loops() throws Exception {
        var scenes=new ArrayList<Scene>();
        for(String creature:TestPack.CREATURES)for(var clip:TestPack.clips(creature).entrySet())if(clip.getValue())
            scenes.add(new Scene("loop "+creature+" "+clip.getKey(),creature+".bbmodel",1,clip.getKey(),true,(t,m,h)->{}));
        return scenes;
    }
    static List<Scene> scenes() {
        Drive none=(t,m,h)->{};String T=TestPack.TICKTICK,G=TestPack.GOLEM,L=SyntheticRigs.LARGE,H=TestPack.HOUND;
        return List.of(
                new Scene("golem walk loop, stands",G,2,"walk",false,none),
                new Scene("ticktick walk loop, stands",T,1,"walk",false,none),
                new Scene("large idle loop, stands",L,1,"idle",true,none),
                new Scene("ticktick walks a circle .15 b/t",T,1,"walk",false,along(t->circleAt(t,8,.15))),
                new Scene("hound runs a circle .3 b/t",H,1,"run",true,along(t->circleAt(t,26,.3))),
                new Scene("large flies a circle .4 b/t",L,1,"fly",true,along(t->circleAt(t,26,.4))),
                new Scene("ticktick wanders .15 b/t",T,1,"walk",false,wander(.15)),
                new Scene("hound wanders .3 b/t",H,1,"run",true,wander(.3)),
                new Scene("golem attacks every 50",G,2,"walk",false,(t,m,h)->{if(t%50==0)h.playOnce("attack",5,null);}),
                new Scene("large moves every 50",L,1,"idle",true,(t,m,h)->{if(t%50==0)h.playOnce(new String[]{"roar","cast","strike"}[t/50%3],5,null);}),
                new Scene("golem attacks, circles .1 b/t",G,2,"walk",false,(t,m,h)->{along(u->circleAt(u,23,.1)).run(t,m,h);if(t%50==0)h.playOnce("attack",5,null);}),
                new Scene("ticktick grows and shrinks",T,1,"walk",false,(t,m,h)->m.setGlobalScale((float)(1+.3*Math.sin(t*.1)))));
    }
}
