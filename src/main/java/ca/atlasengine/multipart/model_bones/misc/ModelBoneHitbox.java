package ca.atlasengine.multipart.model_bones.misc;

import com.google.gson.JsonArray;
import net.kyori.adventure.util.RGBLike;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.other.InteractionMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.network.packet.server.play.EntityTeleportPacket;
import net.minestom.server.tag.Tag;
import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.animations.BoneAnimation;
import ca.atlasengine.multipart.model_bones.BoneEntity;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import ca.atlasengine.multipart.model_bones.bone_types.HitboxBone;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;

public class ModelBoneHitbox extends ModelBoneImpl implements HitboxBone {
    private static final Tag<String> WSEE = Tag.String("WSEE");
    private final JsonArray cubes;
    private final Collection<ModelBone> illegitimateChildren = new ConcurrentLinkedDeque<>();
    private final Point orgPivot;
    private static final int MAX_CELLS_PER_CUBE=256,MAX_CELLS_PER_BONE=2048;
    private static final double WIRE_SIZE_GRID=1d/64d,MAX_WIRE_SIZE_OVERSHOOT=1d/32d;
    private record Grid(Point size,Point origin,Point pivot,Point rotation,int nx,int ny,int nz) {
        int cells(){return nx*ny*nz;}
    }
    private List<Grid> topology=List.of();
    private List<Point> localCorners = List.of();
    /** Last interaction metadata dimensions; server-side bounding boxes remain exact. */
    private float wireWidth=Float.NaN,wireHeight=Float.NaN;

    /** Authored cell corners in the engine's mirrored geometry coordinates. */
    public List<Point> getLocalCorners() { return localCorners; }

    public ModelBoneHitbox(Point pivot, String name, Point rotation, GenericModel model, Point newOffset, double sizeX, double sizeY, JsonArray cubes, boolean parent, float scale) {
        super(pivot, name, rotation, model, scale);

        this.orgPivot = pivot;
        this.cubes = cubes;

        if (parent) {
            generateStands(cubes, pivot, name, rotation, model);
            this.offset = null;
        } else {
            if (this.offset != null) {
                this.stand = new BoneEntity(EntityType.INTERACTION, model, name) {
                    @Override
                    public void updateNewViewer(@NotNull Player player) {
                        super.updateNewViewer(player);

                        EntityTeleportPacket packet = new EntityTeleportPacket(this.getEntityId(), this.position, Vec.ZERO, 0, false);
                        player.sendPacket(packet);
                    }
                };

                this.stand.setTag(WSEE, "hitbox");
                this.offset = newOffset;

                InteractionMeta meta = (InteractionMeta) this.stand.getEntityMeta();
                meta.setHeight((float) (sizeY / 4f) * Math.abs(scale));
                meta.setWidth((float) (sizeX / 4f) * Math.abs(scale));
                meta.setResponse(true);

                this.stand.setBoundingBox(sizeX / 4f * Math.abs(scale), sizeY / 4f * Math.abs(scale), sizeX / 4f * Math.abs(scale));
            }
        }
    }

    public void addViewer(Player player) {
        if (this.stand != null) this.stand.addViewer(player);
        illegitimateChildren.forEach(modelBone -> modelBone.addViewer(player));
    }

    public void removeViewer(Player player) {
        if (this.stand != null) this.stand.removeViewer(player);
        illegitimateChildren.forEach(modelBone -> modelBone.removeViewer(player));
    }

    @Override
    public void setGlobalScale(float scale) {
        if (!Float.isFinite(scale)) throw new IllegalArgumentException("Hitbox scale must be finite");
        if (stand != null) {super.setGlobalScale(scale);draw();return;}
        // Plan before changing scale or retiring entities: pathological geometry must leave
        // the existing collision cells intact, rather than fail midway through rebuilding.
        var plan=partition(cubes,scale);
        ModelBoneImpl.beginDrawFrame();validatePlan(plan,scale);
        if(topology.equals(plan)) {
            super.setGlobalScale(scale);
            illegitimateChildren.forEach(child->child.setGlobalScale(scale));
            return;
        }
        var replacements=createCells(plan,orgPivot,name,rotation,model,scale);
        try {
            for(var child:replacements) {
                child.setParent(getParent());allAnimations.forEach(child::addAnimation);
                if(model.getInstance()!=null)child.spawn(model.getInstance(),child.calculatePosition().add(model.getPosition())).join();
                child.draw();
            }
        } catch(RuntimeException failure) {
            replacements.forEach(ModelBone::destroy);throw failure;
        }
        var previous=List.copyOf(illegitimateChildren);
        super.setGlobalScale(scale);topology=plan;
        illegitimateChildren.clear();illegitimateChildren.addAll(replacements);
        previous.forEach(ModelBone::destroy);
        if(model.getInstance()!=null)for(var child:replacements)model.getViewers().forEach(child::addViewer);
    }

    /** Resource/geometry preflight for atomic standard model scale validation; creates no entities. */
    @ApiStatus.Internal
    public void validateGlobalScale(float scale) {
        if(!Float.isFinite(scale))throw new IllegalArgumentException("Hitbox scale must be finite");
        if(stand!=null)return;
        var plan=partition(cubes,scale);ModelBoneImpl.beginDrawFrame();validatePlan(plan,scale);
    }
    private void validatePlan(List<Grid> plan,float targetScale) {
        Point root=model.getPosition()==null?Vec.ZERO:model.getPosition();
        for(var grid:plan) {
            double width=Math.max(grid.size.x()/grid.nx,grid.size.z()/grid.nz),height=grid.size.y()/grid.ny;
            if(!Float.isFinite((float)(width/4f)*Math.abs(targetScale)) || !Float.isFinite((float)(height/4f)*Math.abs(targetScale)))
                throw new IllegalArgumentException("Hitbox dimensions exceed finite interaction bounds");
            var points=new ArrayList<Point>(8);
            for(int dx=0;dx<2;dx++)for(int dy=0;dy<2;dy++)for(int dz=0;dz<2;dz++) {
                Point point=grid.origin.add(grid.size.x()*dx,grid.size.y()*dy,grid.size.z()*dz).mul(-1,1,1);
                point=calculateRotation(point,grid.rotation,grid.pivot);finite(point);
                point=calculateGlobalRotation(applyTransform(point)).div(4).mul(targetScale).add(root);finite(point);points.add(point);
            }
            // Affine edge vectors give each partition cell's exact transformed AABB size.
            Point x=points.get(4).sub(points.get(0)).div(grid.nx),y=points.get(2).sub(points.get(0)).div(grid.ny),z=points.get(1).sub(points.get(0)).div(grid.nz);
            double sx=Math.abs(x.x())+Math.abs(y.x())+Math.abs(z.x()),sy=Math.abs(x.y())+Math.abs(y.y())+Math.abs(z.y()),sz=Math.abs(x.z())+Math.abs(y.z())+Math.abs(z.z());
            if(!Float.isFinite((float)(Math.ceil(Math.max(sx,sz)*1024)/1024)) || !Float.isFinite((float)(Math.ceil(sy*1024)/1024)))
                throw new IllegalArgumentException("Transformed hitbox dimensions exceed finite interaction bounds");
            interactionWireSize(Math.max(sx,sz),Float.NaN);
            interactionWireSize(sy,Float.NaN);
        }
    }

    @Override
    public void removeGlowing() {
    }

    @Override
    public void setGlowing(RGBLike color) {
    }

    @Override
    public void removeGlowing(Player player) {
    }

    @Override
    public void setGlowing(Player player, RGBLike color) {
    }

    @Override
    public void attachModel(GenericModel model) {
        throw new UnsupportedOperationException("Cannot attach a model to a hitbox");
    }

    @Override
    public List<GenericModel> getAttachedModels() {
        return List.of();
    }

    @Override
    public void detachModel(GenericModel model) {
        throw new UnsupportedOperationException("Cannot detach a model from a hitbox");
    }

    @Override
    public void setGlobalRotation(double yaw, double pitch) {
    }

    public void generateStands(JsonArray cubes, Point pivotPos, String name, Point boneRotation, GenericModel genericModel) {
        var plan=partition(cubes,scale);validatePlan(plan,scale);
        var cells=createCells(plan,pivotPos,name,boneRotation,genericModel,scale);
        topology=plan;illegitimateChildren.addAll(cells);
    }

    /**
     * Bound subdivisions while retaining every authored cube's full outer coverage. At giant
     * scales, coarser rotated AABBs include more empty space; cell precision is intentionally
     * reduced instead of allocating an unbounded number of interaction entities.
     */
    private static List<Grid> partition(JsonArray cubes,float scale) {
        var authored=new ArrayList<Grid>();
        for(var element:cubes) {
            var cube=element.getAsJsonObject();
            Point size=ModelEngine.getPos(cube.get("size")).orElse(Vec.ZERO);
            Point origin=ModelEngine.getPos(cube.get("origin")).orElse(Vec.ZERO);
            Point pivot=ModelEngine.getPos(cube.get("pivot")).orElse(Vec.ZERO).mul(-1,1,1);
            Point rotation=ModelEngine.getPos(cube.get("rotation")).orElse(Vec.ZERO).mul(-1,-1,1);
            finite(size);finite(origin);finite(pivot);finite(rotation);
            if(size.x()<=0 || size.y()<=0 || size.z()<=0)continue;
            if(authored.size()==MAX_CELLS_PER_BONE)throw new IllegalArgumentException("Hitbox exceeds authored-cube resource limit");
            authored.add(new Grid(size,origin,pivot,rotation,1,1,1));
        }
        var result=new ArrayList<Grid>();int remaining=MAX_CELLS_PER_BONE;
        for(int index=0;index<authored.size();index++) {
            var cube=authored.get(index);int budget=Math.min(MAX_CELLS_PER_CUBE,remaining-(authored.size()-index-1));
            double side=Math.max(Math.min(cube.size.x(),Math.min(cube.size.y(),cube.size.z())),.5);
            double limit=scale==0?Double.POSITIVE_INFINITY:16d/Math.abs(scale);
            while(side>limit) {
                double smaller=side/2;
                if(smaller==0 || cellCount(cube.size,smaller,budget)>budget)break;
                side=smaller;
            }
            while(cellCount(cube.size,side,budget)>budget) {
                side*=2;if(!Double.isFinite(side)){side=Math.max(cube.size.x(),Math.max(cube.size.y(),cube.size.z()));break;}
            }
            int nx=(int)Math.max(1,Math.ceil(cube.size.x()/side)),ny=(int)Math.max(1,Math.ceil(cube.size.y()/side)),nz=(int)Math.max(1,Math.ceil(cube.size.z()/side));
            var grid=new Grid(cube.size,cube.origin,cube.pivot,cube.rotation,nx,ny,nz);
            result.add(grid);remaining-=grid.cells();
        }
        return List.copyOf(result);
    }
    private static long cellCount(Point size,double side,int budget) {
        long x=(long)Math.min(budget+1,Math.max(1,Math.ceil(size.x()/side)));
        long y=(long)Math.min(budget+1,Math.max(1,Math.ceil(size.y()/side)));
        long z=(long)Math.min(budget+1,Math.max(1,Math.ceil(size.z()/side)));return x*y*z;
    }
    private List<ModelBoneHitbox> createCells(List<Grid> plan,Point pivotPos,String name,Point boneRotation,GenericModel genericModel,float targetScale) {
        var result=new ArrayList<ModelBoneHitbox>();
        try {
            for(var grid:plan)for(int x=0;x<grid.nx;x++)for(int y=0;y<grid.ny;y++)for(int z=0;z<grid.nz;z++) {
                var corners=new ArrayList<Point>(8);
                for(int dx=0;dx<2;dx++)for(int dy=0;dy<2;dy++)for(int dz=0;dz<2;dz++) {
                    Point point=grid.origin.add(grid.size.x()*(x+dx)/grid.nx,grid.size.y()*(y+dy)/grid.ny,grid.size.z()*(z+dz)/grid.nz).mul(-1,1,1);
                    point=calculateRotation(point,grid.rotation,grid.pivot);finite(point);corners.add(point);
                }
                Point center=Vec.ZERO;for(Point corner:corners)center=center.add(corner.div(8));finite(center);
                double width=Math.max(grid.size.x()/grid.nx,grid.size.z()/grid.nz),height=grid.size.y()/grid.ny;
                if(!Float.isFinite((float)(width/4*Math.abs(targetScale))) || !Float.isFinite((float)(height/4*Math.abs(targetScale))))
                    throw new IllegalArgumentException("Hitbox dimensions exceed finite interaction bounds");
                var child=new ModelBoneHitbox(pivotPos,name,boneRotation,genericModel,center,width,height,cubes,false,targetScale);
                child.localCorners=List.copyOf(corners);result.add(child);
            }
            return result;
        } catch(RuntimeException failure){result.forEach(ModelBone::destroy);throw failure;}
    }
    private static void finite(Point point) {
        if(!Double.isFinite(point.x())||!Double.isFinite(point.y())||!Double.isFinite(point.z()))throw new IllegalArgumentException("Hitbox geometry must be finite");
    }

    /** Outward metadata rounding with bounded hysteresis; this never changes the authoritative AABB. */
    private static float interactionWireSize(double required,float previous) {
        if(!Double.isFinite(required)||required<0)throw new IllegalArgumentException("Interaction dimensions must be finite and nonnegative");
        if(Float.isFinite(previous)&&previous>=required&&previous-required<=MAX_WIRE_SIZE_OVERSHOOT)return previous;
        double rounded=Math.ceil(required/WIRE_SIZE_GRID)*WIRE_SIZE_GRID;
        float result=(float)rounded;
        if(result<required)result=Math.nextUp(result);
        if(!Float.isFinite(result)||result<required||result-required>MAX_WIRE_SIZE_OVERSHOOT)
            throw new IllegalArgumentException("Interaction dimensions cannot be represented within the wire-size overshoot limit");
        return result;
    }

    @Override
    public void setParent(ModelBone parent) {
        super.setParent(parent);
        this.illegitimateChildren.forEach(modelBone -> modelBone.setParent(parent));
    }

    @Override
    public Point getPosition() {
        return stand == null ? calculateGlobalRotation(applyTransform(orgPivot)).div(4).mul(scale).add(model.getPosition()) : stand.getPosition();
    }

    @Override
    public @NotNull Collection<ModelBone> getChildren() {
        return this.illegitimateChildren;
    }

    @Override
    public CompletableFuture<Void> spawn(Instance instance, Pos position) {
        var tasks = new ArrayList<CompletableFuture<Void>>();
        for (ModelBone child : illegitimateChildren)
            tasks.add(child.spawn(instance,child.calculatePosition().add(model.getPosition())));
        tasks.add(super.spawn(instance,position));
        return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).thenRun(this::draw);
    }

    @Override
    public CompletableFuture<Void> moveToInstance(Instance instance, Pos position) {
        var tasks = new ArrayList<CompletableFuture<Void>>();
        for (ModelBone child : illegitimateChildren)
            tasks.add(child.moveToInstance(instance, child.calculatePosition().add(model.getPosition())));
        tasks.add(super.moveToInstance(instance, position));
        return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).thenRun(this::draw);
    }

    @Override
    public void removeAnimation(BoneAnimation animation) {
        super.removeAnimation(animation);
        this.illegitimateChildren.forEach(child -> child.removeAnimation(animation));
    }

    @Override
    public void addAnimation(BoneAnimation animation) {
        super.addAnimation(animation);
        this.illegitimateChildren.forEach(modelBone -> modelBone.addAnimation(animation));
    }

    @Override
    public void setState(String state) {
    }

    private record Bounds(Point minimum, Point maximum) {
        Pos position() { return new Pos((minimum.x()+maximum.x())/2,minimum.y(),(minimum.z()+maximum.z())/2); }
    }

    private Bounds bounds() {
        if(localCorners.size()==8 && hasStandardAffineTransform()) {
            // Authored cells are parallelepipeds even after cube rotation and hierarchy
            // shear. Four transformed corners give their three exact affine edge vectors.
            Point origin=worldCorner(localCorners.get(0));
            Point x=worldCorner(localCorners.get(4)).sub(origin),y=worldCorner(localCorners.get(2)).sub(origin),z=worldCorner(localCorners.get(1)).sub(origin);
            return new Bounds(origin.add(Math.min(0,x.x())+Math.min(0,y.x())+Math.min(0,z.x()),Math.min(0,x.y())+Math.min(0,y.y())+Math.min(0,z.y()),Math.min(0,x.z())+Math.min(0,y.z())+Math.min(0,z.z())),
                    origin.add(Math.max(0,x.x())+Math.max(0,y.x())+Math.max(0,z.x()),Math.max(0,x.y())+Math.max(0,y.y())+Math.max(0,z.y()),Math.max(0,x.z())+Math.max(0,y.z())+Math.max(0,z.z())));
        }
        Point minimum=new Vec(Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY);
        Point maximum=new Vec(Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY);
        for (Point local : localCorners) {
            Point world=worldCorner(local);
            minimum=new Vec(Math.min(minimum.x(),world.x()),Math.min(minimum.y(),world.y()),Math.min(minimum.z(),world.z()));
            maximum=new Vec(Math.max(maximum.x(),world.x()),Math.max(maximum.y(),world.y()),Math.max(maximum.z(),world.z()));
        }
        return new Bounds(minimum,maximum);
    }
    private Point worldCorner(Point local) {return calculateGlobalRotation(applyTransform(local)).div(4).mul(scale).add(model.getPosition());}

    @Override
    public Pos calculatePosition() {
        if (!localCorners.isEmpty()) return bounds().position().sub(model.getPosition());
        if (offset==null) return Pos.ZERO;
        Point p = calculateGlobalRotation(applyTransform(offset)).div(4).mul(scale);
        return new Pos(p.x(), p.y(), p.z());
    }

    @Override
    public void destroy() {
        super.destroy();
        illegitimateChildren.forEach(ModelBone::destroy);
        illegitimateChildren.clear();
    }

    @Override
    public Point calculateRotation() {
        return Vec.ZERO;
    }

    @Override
    public Point calculateScale() {
        return Vec.ZERO;
    }

    @Override
    public void teleport(Point position) {
        draw();
    }

    public void draw() {
        children.forEach(ModelBone::draw);
        illegitimateChildren.forEach(ModelBone::draw);
        if (offset == null || stand == null || stand.isRemoved()) return;
        Pos position;
        if (!localCorners.isEmpty()) {
            Bounds bounds=bounds();position=bounds.position();
            Point size=bounds.maximum.sub(bounds.minimum);
            // Server collision can use a rectangular AABB. Vanilla interaction entities expose
            // one horizontal width: round its conservative envelope outward, independently.
            float width=interactionWireSize(Math.max(size.x(),size.z()),wireWidth);
            float height=interactionWireSize(size.y(),wireHeight);
            // Validate both representations before mutating server collision state.
            stand.setBoundingBox(size.x(),size.y(),size.z());
            var meta=(InteractionMeta)stand.getEntityMeta();
            if(meta.getWidth()!=width||meta.getHeight()!=height) {
                meta.setNotifyAboutChanges(false);
                if(meta.getWidth()!=width)meta.setWidth(width);
                if(meta.getHeight()!=height)meta.setHeight(height);
                meta.setNotifyAboutChanges(true);
            }
            wireWidth=width;wireHeight=height;
        } else position=calculatePosition().add(model.getPosition());
        // Collision state must match this animation frame. A separate lerp task introduced lag
        // and its sqrt(.005) deadband already exceeded the 1/16-block accuracy target.
        if (stand.getInstance() != null && !stand.getPosition().samePoint(position)) {
            if (!stand.getInstance().isChunkLoaded(position)) stand.teleport(position);
            else stand.refreshPosition(position,true);
        }
    }
}
