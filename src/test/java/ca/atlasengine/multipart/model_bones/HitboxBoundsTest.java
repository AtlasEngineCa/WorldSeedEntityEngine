package ca.atlasengine.multipart.model_bones;

import com.google.gson.JsonParser;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.model_bones.misc.ModelBoneHitbox;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HitboxBoundsTest {
    @Test void affineEdgeBoundsMatchAllEightCornersAndCustomTransformsKeepTheirOriginalPath() {
        MinecraftServer.init();
        try {
            for(boolean custom:new boolean[]{false,true}) {
                Model model=new Model();model.setPosition(new Pos(10,20,30));
                var cubes=JsonParser.parseString("[{\"origin\":[-2,-3,-1],\"size\":[4,6,2],\"rotation\":[23,37,19],\"pivot\":[1,2,-1]}]").getAsJsonArray();
                ModelBoneImpl parent=custom?new ca.atlasengine.multipart.model_bones.misc.ModelBoneVFX(Vec.ZERO,"parent",Vec.ZERO,model,1) {
                    @Override public Point applyTransform(Point p) {var q=super.applyTransform(p);return q.add(q.y()*q.z()*.05,q.x()*q.z()*.03,0);}
                }:new ca.atlasengine.multipart.model_bones.misc.ModelBoneVFX(Vec.ZERO,"parent",Vec.ZERO,model,1);
                var box=new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,model,Vec.ZERO,0,0,cubes,true,1);
                box.setParent(parent);parent.addChild(box);model.addPart(parent);model.install(box);
                try {
                    for(int frame=0;frame<80;frame++) {
                        double t=frame*.17;
                        parent.setProceduralTransform(new Vec(41*Math.sin(t),73*Math.cos(t),29*Math.sin(t*.7)),new Vec(Math.sin(t),Math.cos(t),.3),new Vec(-1.5,.5+.2*Math.cos(t),1.3));
                        model.setGlobalRotation(frame*7,21*Math.sin(t));model.setGlobalScale(frame%2==0?.7f:-.8f);model.draw();
                        for(var child:box.getChildren()) {
                            var cell=(ModelBoneHitbox)child;Point minimum=new Vec(Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY),maximum=new Vec(Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY);
                            for(var corner:cell.getLocalCorners()) {
                                var p=cell.calculateGlobalRotation(cell.applyTransform(corner)).div(4).mul(model.getGlobalScale()).add(model.getPosition());
                                minimum=new Vec(Math.min(minimum.x(),p.x()),Math.min(minimum.y(),p.y()),Math.min(minimum.z(),p.z()));
                                maximum=new Vec(Math.max(maximum.x(),p.x()),Math.max(maximum.y(),p.y()),Math.max(maximum.z(),p.z()));
                            }
                            var entity=cell.getEntity();
                            BoneTransformTest.assertPoint(minimum,entity.getPosition().add(entity.relativeStart()),1e-10);
                            BoneTransformTest.assertPoint(maximum,entity.getPosition().add(entity.relativeEnd()),1e-10);
                        }
                    }
                } finally {model.destroy();}
            }
        } finally {MinecraftServer.stopCleanly();}
    }
    static class Model extends GenericModelImpl {
        @Override public String getId(){return "analytic_hitbox_test";}
        @Override public Point getOffset(String name){return Vec.ZERO;}
        @Override public Point getDiff(String name){return null;}
        void addPart(ModelBone bone){parts.put(bone.getName(),bone);}
        void install(ModelBoneHitbox bone){
            instance=MinecraftServer.getInstanceManager().createInstanceContainer();
            for(int x=-1;x<=1;x++)for(int z=-1;z<=2;z++)instance.loadChunk(x,z).join();
            parts.put(bone.getName(),bone);bone.spawn(instance,getPosition()).join();
        }
    }
    static void bounds(Model model,Point minimum,Point maximum) {
        model.draw();
        BoneTransformTest.assertPoint(minimum,model.relativeStart(),1e-6);
        BoneTransformTest.assertPoint(maximum,model.relativeEnd(),1e-6);
        for(var bone:model.getParts())if(bone.getEntity()!=null) {
            var meta=(net.minestom.server.entity.metadata.other.InteractionMeta)bone.getEntity().getEntityMeta();
            assertTrue(meta.getWidth()+1e-7>=bone.getEntity().getBoundingBox().width());
            assertTrue(meta.getWidth()+1e-7>=bone.getEntity().getBoundingBox().depth());
            assertTrue(meta.getHeight()+1e-7>=bone.getEntity().getBoundingBox().height());
        }
    }
    @Test void exactRectangularBoundsFollowPitchScaleAndSubDeadbandMotionWithoutASecondClock() {
        MinecraftServer.init();
        try {
            Model model=new Model();model.setPosition(new Pos(10,20,30));
            var cubes=JsonParser.parseString("[{\"origin\":[0,0,0],\"size\":[4,8,12]}]").getAsJsonArray();
            var box=new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,model,Vec.ZERO,0,0,cubes,true,1);
            model.install(box);
            bounds(model,new Vec(0,0,-3),new Vec(1,2,0));
            assertTrue(model.intersectBox(new Vec(-.5,-1,1.5),new net.minestom.server.collision.BoundingBox(.2,.2,.2)));
            assertFalse(model.intersectBox(new Vec(-5,-1,1.5),new net.minestom.server.collision.BoundingBox(.2,.2,.2)));
            var old=box.getChildren().iterator().next();var before=old.getEntity().getPosition();
            model.setPosition(model.getPosition().add(.001,0,0));model.draw();
            assertEquals(.001,old.getEntity().getPosition().x()-before.x(),1e-10,"Small movement must not be lost to a deadband");
            model.setGlobalRotation(90,0);bounds(model,new Vec(0,0,0),new Vec(3,2,1));
            model.setGlobalRotation(0,90);bounds(model,new Vec(0,-3,-2),new Vec(1,0,0));
            model.setGlobalRotation(0,0);model.setGlobalScale(-1);bounds(model,new Vec(-1,-2,0),new Vec(0,0,3));
            assertTrue(model.getParts().contains(old),"Sign changes with identical partitions retain collision cells");
            assertFalse(old.getEntity().isRemoved());
            model.setGlobalScale(0);bounds(model,Vec.ZERO,Vec.ZERO);
            assertThrows(IllegalArgumentException.class,()->model.setGlobalScale(Float.NaN));
            model.setGlobalScale(1);bounds(model,new Vec(0,0,-3),new Vec(1,2,0));model.destroy();
        } finally {MinecraftServer.stopCleanly();}
    }
    @Test void ordinaryAnimatedScaleReusesCellsAndKeepsExactAuthoritativeBounds() {
        MinecraftServer.init();
        try {
            Model model=new Model();model.setPosition(new Pos(10,20,30));
            var cubes=JsonParser.parseString("[{\"origin\":[0,0,0],\"size\":[4,8,12]}]").getAsJsonArray();
            var box=new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,model,Vec.ZERO,0,0,cubes,true,.7f);model.install(box);
            var original=java.util.List.copyOf(box.getChildren());model.setGlobalRotation(90,0);
            for(float scale:new float[]{.6f,.7f,.8f,-.8f,-.6f}) {
                model.setGlobalScale(scale);
                if(scale>=0)bounds(model,Vec.ZERO,new Vec(3*scale,2*scale,scale));
                else bounds(model,new Vec(3*scale,2*scale,scale),Vec.ZERO);
                assertEquals(original,java.util.List.copyOf(box.getChildren()),"Unchanged partition must preserve cell identities");
                for(var cell:original)assertFalse(cell.getEntity().isRemoved());
            }
            model.destroy();
        } finally {MinecraftServer.stopCleanly();}
    }
    @Test void giantScaleIsBoundedAndCoarseCellsRetainFullAuthoredCoverageWithoutSpawningAWorld() {
        MinecraftServer.init();
        try {
            Model model=new Model();model.setPosition(Pos.ZERO);
            var cubes=JsonParser.parseString("[{\"origin\":[0,0,0],\"size\":[4,8,12]}]").getAsJsonArray();
            var box=new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,model,Vec.ZERO,0,0,cubes,true,1);
            try {
                box.setGlobalScale(100);assertFalse(box.getChildren().isEmpty());assertTrue(box.getChildren().size()<=256);
                Point minimum=new Vec(Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY),maximum=new Vec(Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY);
                for(var cell:box.getChildren()) {
                    Point a=cell.calculatePosition().add(cell.getEntity().relativeStart()),b=cell.calculatePosition().add(cell.getEntity().relativeEnd());
                    minimum=new Vec(Math.min(minimum.x(),a.x()),Math.min(minimum.y(),a.y()),Math.min(minimum.z(),a.z()));
                    maximum=new Vec(Math.max(maximum.x(),b.x()),Math.max(maximum.y(),b.y()),Math.max(maximum.z(),b.z()));
                }
                BoneTransformTest.assertPoint(new Vec(0,0,-300),minimum,1e-5);BoneTransformTest.assertPoint(new Vec(100,200,0),maximum,1e-5);
            } finally {box.destroy();model.destroy();}
            Model crowded=new Model();crowded.setPosition(Pos.ZERO);var many=new com.google.gson.JsonArray();
            for(int i=0;i<40;i++)many.add(JsonParser.parseString("{\"origin\":[0,0,0],\"size\":[32,32,32]}"));
            var bounded=new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,crowded,Vec.ZERO,0,0,many,true,100);
            try {assertTrue(bounded.getChildren().size()<=2048);}
            finally {bounded.destroy();crowded.destroy();}
        } finally {MinecraftServer.stopCleanly();}
    }
    @Test void impossiblePartitionsRejectBeforeChangingModelScaleOrAnyPart() {
        MinecraftServer.init();
        try {
            Model model=new Model();model.setPosition(Pos.ZERO);
            var cubes=JsonParser.parseString("[{\"origin\":[0,0,0],\"size\":[4,8,12]}]").getAsJsonArray();
            var box=new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,model,Vec.ZERO,0,0,cubes,true,1);model.install(box);
            int[] customUpdates={0};
            model.addPart(new ca.atlasengine.multipart.model_bones.misc.ModelBoneVFX(Vec.ZERO,"other",Vec.ZERO,model,1){
                @Override public void setGlobalScale(float scale){customUpdates[0]++;super.setGlobalScale(scale);}
            });
            try {
                var original=java.util.List.copyOf(box.getChildren());float previousScale=model.getGlobalScale();
                var positions=original.stream().map(cell->cell.getEntity().getPosition()).toList();
                for(int i=0;i<2048;i++)cubes.add(cubes.get(0).deepCopy());
                assertThrows(IllegalArgumentException.class,()->model.setGlobalScale(100));
                assertEquals(previousScale,model.getGlobalScale());assertEquals(0,customUpdates[0],"No part setter runs before standard hitbox preflight succeeds");
                assertEquals(original,java.util.List.copyOf(box.getChildren()));
                assertEquals(positions,original.stream().map(cell->cell.getEntity().getPosition()).toList());
                for(var cell:original)assertFalse(cell.getEntity().isRemoved());
            } finally {model.destroy();}
        } finally {MinecraftServer.stopCleanly();}
    }
    @Test void authoredCubeRotationAndSmallCubeDimensionsArePreserved() {
        MinecraftServer.init();
        try {
            Model model=new Model();model.setPosition(Pos.ZERO);
            var cubes=JsonParser.parseString("[{\"origin\":[0,0,0],\"size\":[.1,.2,.1],\"rotation\":[0,0,90],\"pivot\":[0,0,0]}]").getAsJsonArray();
            model.install(new ModelBoneHitbox(Vec.ZERO,"hitbox",Vec.ZERO,model,Vec.ZERO,0,0,cubes,true,1));
            bounds(model,new Vec(0,-.025,-.025),new Vec(.05,0,0));model.destroy();
        } finally {MinecraftServer.stopCleanly();}
    }
}
