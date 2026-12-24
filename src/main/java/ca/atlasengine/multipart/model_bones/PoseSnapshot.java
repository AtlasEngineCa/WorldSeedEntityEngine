package ca.atlasengine.multipart.model_bones;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.Quaternion;

import java.util.*;

/**
 * Immutable local poses and their composed hierarchy. Capturing never advances animation clocks.
 * GPU encoding and authoritative attachment/hitbox queries can consume the same snapshot. Root
 * state and procedural inputs are captured at their current values; callers must provide known
 * future inputs separately rather than treating this as a prediction of external movement.
 */
@org.jetbrains.annotations.ApiStatus.Internal
public final class PoseSnapshot {
    public record Root(Point position, Point pivot, Quaternion rotation, double scale) {
        public Root {
            position = copy(position); pivot = copy(pivot); Objects.requireNonNull(rotation);
            if (!Double.isFinite(scale)) throw new IllegalArgumentException("Non-finite root scale");
        }
        public static Root capture(GenericModelImpl model) {
            return new Root(model.getPosition(),model.getPivot(),model.getGlobalDisplayRotation(),model.getGlobalScale());
        }
        public Point apply(Point point) {
            return rotation.transform(point.sub(pivot)).add(pivot).mul(scale / 4).add(position);
        }
    }

    /**
     * The bones of a pose and their parents. Poses share it, so a pose is two arrays, and what
     * walks a whole rig hundreds of times for one curve looks no names up.
     */
    public static final class Rig {
        private final String[] names;
        private final int[] parents;
        /** Every bone after its parent. */
        private final int[] order;
        private final Map<String,Integer> indices;

        /** @param names the bones in the order of their indices; every parent must be one of them */
        public Rig(Collection<String> names,Map<String,String> parents) {
            this.names=names.toArray(String[]::new);
            int count=this.names.length;
            this.parents=new int[count];order=new int[count];indices=LinkedHashMap.newLinkedHashMap(count);
            for(int i=0;i<count;i++)
                if(indices.putIfAbsent(Objects.requireNonNull(this.names[i]),i)!=null)throw new IllegalArgumentException("Duplicate bone name: "+this.names[i]);
            for(int i=0;i<count;i++) {
                String parent=parents.get(this.names[i]);
                if(parent!=null && !indices.containsKey(parent))throw new IllegalArgumentException("Missing parent pose: "+parent);
                this.parents[i]=parent==null?-1:indices.get(parent);
            }
            var placed=new boolean[count];int at=0;
            for(int i=0;i<count;i++) {
                int depth=0;
                for(int bone=i;bone>=0 && !placed[bone];bone=this.parents[bone])
                    if(++depth>count-at)throw new IllegalArgumentException("Cycle in bone hierarchy: "+this.names[i]);
                int next=at+=depth;
                for(int bone=i;depth-->0;bone=this.parents[bone]){placed[bone]=true;order[--next]=bone;}
            }
        }
        public int index(String bone) {
            var index=indices.get(bone);
            if(index==null)throw new IllegalArgumentException("Bone not captured: "+bone);
            return index;
        }
        /** The same, faster when the bone is where it is expected to be: rigs of one model have one order. */
        public int index(String bone,int expected) {
            return expected>=0 && expected<names.length && names[expected].equals(bone)?expected:index(bone);
        }
        public String name(int bone){return names[bone];}
        /** The index of a bone's parent, or -1. */
        public int parent(int bone){return parents[bone];}
        public int size(){return names.length;}
    }

    private final Rig rig;
    private final ModelBoneImpl.LocalPose[] locals;
    private final BoneTransform[] world;
    private final Root root;
    private LocalKey localKey;
    private static final class LocalKey {
        private final Rig rig;
        private final ModelBoneImpl.LocalPose[] locals;
        private final int hash;
        LocalKey(Rig rig,ModelBoneImpl.LocalPose[] locals) {
            this.rig=rig;this.locals=locals;
            int sum=0;for(int i=0;i<locals.length;i++)sum+=rig.names[i].hashCode()^locals[i].hashCode();
            hash=sum;
        }
        @Override public int hashCode(){return hash;}
        @Override public boolean equals(Object other) {
            if(this==other)return true;
            if(!(other instanceof LocalKey key) || hash!=key.hash)return false;
            if(rig==key.rig || Arrays.equals(rig.names,key.rig.names))return Arrays.equals(locals,key.locals);
            if(!rig.indices.keySet().equals(key.rig.indices.keySet()))return false;
            for(int i=0;i<locals.length;i++)if(!locals[i].equals(key.locals[key.rig.index(rig.names[i])]))return false;
            return true;
        }
    }

    /** Immutable value key for local channels/pivots only. Callers must separately bind the rig. */
    public Object localCacheKey() {
        var key=localKey;if(key==null)localKey=key=new LocalKey(rig,locals);return key;
    }

    private PoseSnapshot(Rig rig,ModelBoneImpl.LocalPose[] locals,BoneTransform[] world,Root root,LocalKey localKey) {
        this.rig=rig;this.locals=locals;this.world=world;this.root=root;this.localKey=localKey;
    }

    /** Retarget only the world root; immutable local poses and model-space hierarchy are shared. */
    public PoseSnapshot withRoot(Root root) {
        Objects.requireNonNull(root);return this.root.equals(root)?this:new PoseSnapshot(rig,locals,world,root,localKey);
    }

    public Set<String> boneNames() { return Collections.unmodifiableSet(rig.indices.keySet()); }

    /** Compose decoded GPU local poses using the same hierarchy math as gameplay. */
    public static PoseSnapshot compose(Map<String, ModelBoneImpl.LocalPose> poses,
                                       Map<String, String> parents, Root root) {
        return compose(new Rig(poses.keySet(),parents),poses.values().toArray(ModelBoneImpl.LocalPose[]::new),root);
    }
    /** The same for local poses in the order of the rig's indices. The array belongs to the pose from now on. */
    public static PoseSnapshot compose(Rig rig,ModelBoneImpl.LocalPose[] poses,Root root) {
        Objects.requireNonNull(root);
        if(poses.length!=rig.size())throw new IllegalArgumentException("Pose of another rig");
        var world=new BoneTransform[poses.length];
        for(int bone:rig.order) {
            var p=poses[bone];
            var pose=poses[bone]=new ModelBoneImpl.LocalPose(copy(p.translation()),copy(p.rotation()),copy(p.scale()),copy(p.pivot()));
            var local=new BoneTransform();local.set(pose.rotation(),pose.scale(),pose.pivot(),pose.translation());
            int parent=rig.parents[bone];
            if(parent<0)world[bone]=local;
            else world[parent].multiply(local,world[bone]=new BoneTransform());
        }
        return new PoseSnapshot(rig,poses,world,root,null);
    }

    public Rig rig() { return rig; }
    public ModelBoneImpl.LocalPose local(String bone) { return locals[rig.index(bone)]; }
    public ModelBoneImpl.LocalPose local(int bone) { return locals[bone]; }
    /** Apply the complete hierarchy to a point already in mirrored, quarter-scale engine coordinates. */
    public Point modelPoint(String bone, Point point) {
        return world[rig.index(bone)].apply(point);
    }
    /** Convert an engine-coordinate hitbox corner or attachment point to world blocks. */
    public Point worldPoint(String bone, Point point) { return root.apply(modelPoint(bone,point)); }
    public Root root() { return root; }

    public record SpatialError(double position,double joint) {}
    /**
     * Model-space error of a bone and of the joint to its parent, using the identical affine
     * arithmetic without per-probe lookups/Vec allocations. Bones are indices in each pose's own rig.
     */
    public SpatialError spatialError(int bone,int parent,PoseSnapshot other,int otherBone,int otherParent,Point pivot,List<Point> probes) {
        var a=world[bone];var b=other.world[otherBone];double squared=0;
        for(var p:probes)squared=Math.max(squared,a.distanceSquared(b,p));
        double joint=parent<0?0:a.jointDistanceSquared(world[parent],b,other.world[otherParent],pivot);
        return new SpatialError(Math.sqrt(squared),Math.sqrt(joint));
    }

    private static Point copy(Point point) {
        Objects.requireNonNull(point);
        if (!Double.isFinite(point.x()) || !Double.isFinite(point.y()) || !Double.isFinite(point.z()))
            throw new IllegalArgumentException("Non-finite pose coordinate");
        return point instanceof Vec ? point : new Vec(point.x(),point.y(),point.z());
    }
}
