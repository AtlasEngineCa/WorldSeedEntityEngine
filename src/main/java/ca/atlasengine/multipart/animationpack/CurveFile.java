package ca.atlasengine.multipart.animationpack;

import ca.atlasengine.multipart.animations.*;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;
import ca.atlasengine.multipart.mql.MQLPoint;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The curves fitted in earlier runs, in one file beside the folder of the render pack, so that a server that starts
 * again does not fit them again. Each is stored under a hash of everything that shapes it: the model, its
 * layout in the pack, the keyframes, the phase, the blend and the scale. A clip that changed asks for other
 * hashes, and what was fitted for the old one is not found any more.
 * <p>
 * Without the file, or with one that is damaged or cannot be written, everything works as it does without.
 * It is read and written by a thread of its own, never on a tick.
 */
@org.jetbrains.annotations.ApiStatus.Internal
public final class CurveFile {
    /** Beside the pack's folder and not in it: building the pack again empties that. */
    static Path beside(Path pack){return pack.toAbsolutePath().normalize().resolveSibling(pack.toAbsolutePath().normalize().getFileName()+"-curves.bin");}
    private static final byte[] MAGIC={'W','S','E','E','F','I','T','1'};
    /** Above this size, curves that this run did not use are left out. */
    private static final long LIMIT=64L<<20;
    private static final long SAVE_EVERY_MILLIS=30_000;
    private static final System.Logger LOGGER=System.getLogger(CurveFile.class.getName());
    /** Everything between a keyframe and a curve: a change to any of it may give other curves. */
    private static final List<Class<?>> FITTER=List.of(RuntimePosePredictor.class,RuntimePoseWindow.class,NativePiecewiseChannel.class,NativePoseEncoder.class,
            PackedNativeSamples.class,PoseSnapshot.class,ModelBoneImpl.class,BoneAnimationImpl.class,ModelAnimationClassic.class,CachedFrameProvider.class,
            ComputedFrameProvider.class,Interpolator.class,MQLPoint.class,CurveFile.class);

    /** The first half of a SHA-256. */
    record Key(long first,long second) {}
    /**
     * @param window    null when there is no curve like this one, which takes as long to find out
     * @param error     how far it is from the motion, and before its steps were marked; only for a curve of one tick
     */
    record Curve(RuntimePoseWindow window,RuntimePoseWindow.Error error,RuntimePoseWindow.Error baseError) {}

    static volatile CurveFile current;
    /** The file of the loaded pack, or null. */
    static CurveFile current(){return current;}

    private final Path path;
    private final Map<Key,byte[]> stored=new ConcurrentHashMap<>();
    private final Map<Key,Curve> added=new ConcurrentHashMap<>();
    private final Set<Key> used=ConcurrentHashMap.newKeySet();
    private final Map<RuntimePoseDefinition,byte[]> layouts=Collections.synchronizedMap(new IdentityHashMap<>());
    private volatile boolean unwritable;
    private final java.util.concurrent.atomic.LongAdder asked=new java.util.concurrent.atomic.LongAdder(),answered=new java.util.concurrent.atomic.LongAdder();
    /** How often a model asked for a curve no other model had, and how often one from an earlier run was there for it. */
    public static String report() {
        var file=current;
        return file==null?"no file of fitted curves":file.answered.sum()+" of "+file.asked.sum()+" look-ups answered by "+file.path.getFileName();
    }
    /**
     * {@code -Dwsee.gpu.fillCurves=true}, together with {@code wsee.gpu.fitBudgetMicros=0}: a run that fills the
     * file. With a budget, a curve that takes too long is not kept, so what is missing would depend on the machine.
     */
    public static final boolean FILL=Boolean.getBoolean("wsee.gpu.fillCurves");
    /** Per model and clip: curves this run worked out for the file, and how often there was none to keep. */
    private final Map<String,Map<String,java.util.concurrent.atomic.LongAdder[]>> counts=new ConcurrentHashMap<>();
    void count(String model,String clip,boolean kept) {
        counts.computeIfAbsent(model,name->new ConcurrentHashMap<>()).computeIfAbsent(clip,name->new java.util.concurrent.atomic.LongAdder[]{
                new java.util.concurrent.atomic.LongAdder(),new java.util.concurrent.atomic.LongAdder()})[kept?0:1].increment();
    }
    /**
     * Saves the file now, for the end of a run that is there to fill it, and says what that run added:
     * the curves of each model, and the clips of which some or all are missing.
     */
    public static List<String> contents() {
        var file=current;if(file==null)return List.of("no file of fitted curves");
        file.save();var lines=new ArrayList<String>();
        for(var model:new TreeMap<>(file.counts).entrySet()) {
            long kept=0;var missing=new ArrayList<String>();
            for(var clip:new TreeMap<>(model.getValue()).entrySet()) {
                long has=clip.getValue()[0].sum(),none=clip.getValue()[1].sum();kept+=has;
                if(none>0)missing.add(clip.getKey()+(has==0?" has none":" lacks some")+" ("+has+" kept, "+none+" times not)");
            }
            lines.add(model.getKey()+": "+kept+" curves"+(missing.isEmpty()?"":"; MISSING: "+String.join(", ",missing)));
        }
        lines.add(file.size()+" in "+file.path+(file.unwritable?", which cannot be written":""));
        return lines;
    }

    CurveFile(Path path){this.path=path;}
    /** Uses this file from now on. Its curves are found as soon as the thread has read them. */
    static void open(Path path) {
        var file=new CurveFile(path);
        if(current==null)Runtime.getRuntime().addShutdownHook(new Thread(()->{var last=current;if(last!=null)last.save();}));
        current=file;
        Thread.ofPlatform().daemon().name("wsee-curves").start(()->{
            file.load();
            try {while(current==file){Thread.sleep(SAVE_EVERY_MILLIS);file.save();}}
            catch(InterruptedException stopped){Thread.currentThread().interrupt();}
        });
    }

    // ---- What a curve is stored under ----
    /** Null when a part of the motion has no content to go by, such as a frame provider of the server's own. */
    Key key(RuntimePoseDefinition definition,int maximumTicks,List<Object> motion,PoseSnapshot pose,double scale) {
        try {
            var bytes=new ByteArrayOutputStream(4096);var out=new DataOutputStream(bytes);
            out.write(layouts.computeIfAbsent(definition,CurveFile::layout));
            out.writeInt(maximumTicks);out.writeDouble(scale);
            out.writeDouble(ca.atlasengine.multipart.GpuSettings.getModelBytesPerSecond());
            if(!write(motion,out))return null;
            var rig=pose.rig();out.writeInt(rig.size());
            for(int bone=0;bone<rig.size();bone++) {
                var local=pose.local(bone);out.writeUTF(rig.name(bone));out.writeInt(rig.parent(bone));
                write(local.translation(),out);write(local.rotation(),out);write(local.scale(),out);write(local.pivot(),out);
            }
            var hash=ByteBuffer.wrap(sha256().digest(bytes.toByteArray()));
            return new Key(hash.getLong(),hash.getLong());
        } catch(IOException impossible){throw new UncheckedIOException(impossible);}
    }
    private static byte[] layout(RuntimePoseDefinition definition) {
        try {
            var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);
            out.writeUTF(definition.modelId());out.writeDouble(definition.scale());out.write(definition.palette());
            out.writeInt(definition.nativeHierarchyDepth());out.writeInt(definition.nativeBandBytes());out.writeInt(definition.nativeDenseSlotBytes());
            out.writeBoolean(definition.nativeSampledExpressions());write(definition.nativeExpressions(),out);
            for(var bone:definition.bones()) {
                out.writeUTF(bone.name());out.writeUTF(bone.parent()==null?"":bone.parent());write(bone.pivot(),out);
                out.writeInt(bone.probes().size());for(var probe:bone.probes())write(probe,out);
            }
            return sha256().digest(bytes.toByteArray());
        } catch(IOException impossible){throw new UncheckedIOException(impossible);}
    }
    private static void write(net.minestom.server.coordinate.Point p,DataOutput out) throws IOException {
        out.writeDouble(p.x());out.writeDouble(p.y());out.writeDouble(p.z());
    }
    private static boolean write(Object part,DataOutput out) throws IOException {
        switch(part) {
            case String s->out.writeUTF(s);
            case Double d->out.writeDouble(d);
            case List<?> list->{out.writeInt(list.size());for(var each:list)if(!write(each,out))return false;}
            case ContentKey content->{return content.writeContent(out);}
            case null,default->{return false;}
        }
        return true;
    }
    private static MessageDigest sha256() {
        try {return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }

    // ---- Curves ----
    /** @param pose the pose the curve starts from; null when this curve is not in the file */
    Curve get(Key key,RuntimePoseDefinition definition,PoseSnapshot pose) {
        asked.increment();byte[] bytes=stored.get(key);if(bytes==null)return null;
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            int kind=in.readByte();
            var curve=new Curve((kind&1)==0?null:RuntimePoseWindow.read(in,definition.bones(),pose),(kind&2)==0?null:error(in),(kind&2)==0?null:error(in));
            if(in.read()>=0)throw new IOException("More than a curve");
            used.add(key);answered.increment();return curve;
        } catch(IOException | RuntimeException damaged){stored.remove(key);return null;}
    }
    /** Only for a curve that was fitted in full: never one that settled for less because a tick had no time left. */
    void put(Key key,Curve curve) {
        if(!unwritable && (curve.window()==null || !curve.window().hasExpressions()))added.put(key,curve);
    }
    private static RuntimePoseWindow.Error error(DataInput in) throws IOException {return new RuntimePoseWindow.Error(in.readDouble(),in.readDouble());}
    private static byte[] bytes(Curve curve) throws IOException {
        var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);
        out.writeByte((curve.window()==null?0:1)|(curve.error()==null?0:2));
        if(curve.window()!=null)curve.window().write(out);
        if(curve.error()!=null)for(var error:List.of(curve.error(),curve.baseError())){out.writeDouble(error.position());out.writeDouble(error.joint());}
        return bytes.toByteArray();
    }

    // ---- The file: magic, version, count, curves, and a hash of all that ----
    int size(){return stored.size()+added.size();}
    /** Reads the whole file, or none of it; {@link #save} waits for it. */
    synchronized void load() {
        try {
            if(!Files.isRegularFile(path) || Files.size(path)>LIMIT+(1<<20))return;
            byte[] all=Files.readAllBytes(path);int end=all.length-32;
            if(end<MAGIC.length+36)throw new IOException("too short");
            var hash=sha256();hash.update(all,0,end);
            if(!Arrays.equals(hash.digest(),Arrays.copyOfRange(all,end,all.length)))throw new IOException("its checksum is wrong");
            var in=new DataInputStream(new ByteArrayInputStream(all,0,end));
            if(!Arrays.equals(in.readNBytes(MAGIC.length),MAGIC) || !Arrays.equals(in.readNBytes(32),version())) {
                LOGGER.log(System.Logger.Level.INFO,"The fitted curves in "+path+" are of another version: not used");return;
            }
            var read=new HashMap<Key,byte[]>();
            for(int left=in.readInt();left>0;left--) {
                var key=new Key(in.readLong(),in.readLong());int length=in.readInt();byte[] curve=in.readNBytes(length);
                if(curve.length!=length)throw new IOException("it ends early");
                read.put(key,curve);
            }
            stored.putAll(read);
            LOGGER.log(System.Logger.Level.INFO,read.size()+" fitted curves loaded from "+path);
        } catch(IOException | RuntimeException damaged) {
            LOGGER.log(System.Logger.Level.WARNING,"Not using the fitted curves in "+path+": "+damaged.getMessage());
        }
    }
    /** Writes a new file beside the old one and then puts it in its place, so there is never half a file. */
    synchronized void save() {
        if(added.isEmpty() || unwritable)return;
        Path part=path.resolveSibling(path.getFileName()+".part");
        try {
            for(var entry:List.copyOf(added.entrySet())) {
                stored.put(entry.getKey(),bytes(entry.getValue()));used.add(entry.getKey());added.remove(entry.getKey(),entry.getValue());
            }
            var chosen=new ArrayList<Map.Entry<Key,byte[]>>();long size=0;
            for(boolean wanted:new boolean[]{true,false})for(var entry:stored.entrySet())
                if(used.contains(entry.getKey())==wanted && size+entry.getValue().length+20<=LIMIT){chosen.add(entry);size+=entry.getValue().length+20;}
            // What the file has no room for is let go of here too.
            var names=new HashSet<Key>();for(var entry:chosen)names.add(entry.getKey());stored.keySet().retainAll(names);
            var hash=sha256();
            try(var file=new BufferedOutputStream(Files.newOutputStream(part))) {
                var out=new DataOutputStream(new java.security.DigestOutputStream(file,hash));
                out.write(MAGIC);out.write(version());out.writeInt(chosen.size());
                for(var entry:chosen){out.writeLong(entry.getKey().first());out.writeLong(entry.getKey().second());out.writeInt(entry.getValue().length);out.write(entry.getValue());}
                out.flush();file.write(hash.digest());
            }
            try {Files.move(part,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
            catch(AtomicMoveNotSupportedException plain){Files.move(part,path,StandardCopyOption.REPLACE_EXISTING);}
        } catch(IOException | RuntimeException failure) {
            unwritable=true;added.clear();
            LOGGER.log(System.Logger.Level.WARNING,"Cannot keep the fitted curves in "+path+"; they are fitted again after a restart: "+failure);
            try {Files.deleteIfExists(part);}catch(IOException ignored){}
        }
    }
    private static byte[] version() throws IOException {
        var hash=sha256();
        for(var type:FITTER)try(var in=type.getResourceAsStream(type.getSimpleName()+".class")) {
            if(in==null)throw new IOException("no class file of "+type.getName());
            hash.update(in.readAllBytes());
        }
        return hash.digest();
    }
}
