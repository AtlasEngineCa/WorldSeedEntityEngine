package ca.atlasengine.multipart.performance;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.*;

/**
 * Rigs for what none of the models in the repository has: a hundred bones, a chain of sixteen
 * joints that ends in a long tail, clips made of Molang, keys between ticks and step keys.
 * Everything in them is made up here from plain formulas.
 */
final class SyntheticRigs {
    /** 104 bones, 91 of them animated, 16 deep: wings, limbs, a neck and a tail of 13 joints and a tip. */
    static final String LARGE="synthetic/large_flyer.bbmodel";
    /** 18 bones; its walk has no length, so the clock behind its expressions never starts over. */
    static final String WALKER="synthetic/procedural_walker.bbmodel";
    /** 28, 48 and 85 bones, the most that each size of slot is meant for, and every one of them turns on three axes. */
    static final String BUSY_SMALL="synthetic/busy_28.bbmodel",BUSY_MEDIUM="synthetic/busy_48.bbmodel",BUSY_BIG="synthetic/busy_85.bbmodel";
    static final String TAIL_TIP="tail_tip";
    private SyntheticRigs() {}

    /** One axis: a number, or an expression over {@code query.anim_time}. */
    private interface Curve {Object at(double seconds);}
    private static final class Rig {
        private final JsonArray elements=new JsonArray(),outliner=new JsonArray(),animations=new JsonArray();
        private final Map<String,JsonObject> bones=new LinkedHashMap<>();
        private int cubes;
        Rig bone(String name,String parent,double x,double y,double z) {
            var bone=new JsonObject();bone.addProperty("name",name);bone.addProperty("uuid","bone-"+name);
            bone.add("origin",vector(x,y,z));bone.add("rotation",vector(0,0,0));bone.add("children",new JsonArray());
            (parent==null?outliner:bones.get(parent).getAsJsonArray("children")).add(bone);
            bones.put(name,bone);return this;
        }
        Rig cube(String bone,double x,double y,double z,double width,double height,double depth) {
            var cube=new JsonObject();String id="cube-"+cubes++;
            cube.addProperty("name",id);cube.addProperty("uuid",id);cube.addProperty("type","cube");
            cube.add("from",vector(x-width/2,y-height/2,z-depth/2));cube.add("to",vector(x+width/2,y+height/2,z+depth/2));
            cube.add("origin",vector(x,y,z));cube.add("rotation",vector(0,0,0));
            var faces=new JsonObject();int u=cubes*4%56,v=cubes*4/56*4%28;
            for(String side:List.of("north","east","south","west","up","down")) {
                var face=new JsonObject();var uv=new JsonArray();for(int corner:new int[]{u,v,u+4,v+4})uv.add(corner);
                face.add("uv",uv);face.addProperty("texture",0);faces.add(side,face);
            }
            cube.add("faces",faces);elements.add(cube);bones.get(bone).getAsJsonArray("children").add(id);return this;
        }
        Clip clip(String name,double length,boolean loop) {
            var clip=new JsonObject();clip.addProperty("name",name);clip.addProperty("uuid","clip-"+name);
            clip.addProperty("length",length);clip.addProperty("loop",loop?"loop":"once");
            var animators=new JsonObject();clip.add("animators",animators);animations.add(clip);
            return new Clip(animators,length);
        }
        String json() {
            var model=new JsonObject();var meta=new JsonObject();
            meta.addProperty("format_version","4.5");meta.addProperty("model_format","free");meta.addProperty("box_uv",false);
            var size=new JsonObject();size.addProperty("width",64);size.addProperty("height",32);
            var texture=new JsonObject();texture.addProperty("id","0");texture.addProperty("name","rig.png");texture.addProperty("source",png());
            var textures=new JsonArray();textures.add(texture);
            model.add("meta",meta);model.add("resolution",size);model.add("elements",elements);model.add("outliner",outliner);
            model.add("textures",textures);model.add("animations",animations);
            return model.toString();
        }
    }
    private record Clip(JsonObject animators,double length) {
        private Clip key(String bone,String channel,String interpolation,double time,Object x,Object y,Object z) {
            var animator=animators.getAsJsonObject("bone-"+bone);
            if(animator==null) {
                animator=new JsonObject();animator.addProperty("name",bone);animator.addProperty("type","bone");
                animator.add("keyframes",new JsonArray());animators.add("bone-"+bone,animator);
            }
            var point=new JsonObject();point.addProperty("x",x.toString());point.addProperty("y",y.toString());point.addProperty("z",z.toString());
            var points=new JsonArray();points.add(point);var key=new JsonObject();
            key.addProperty("channel",channel);key.addProperty("time",time);key.addProperty("interpolation",interpolation);
            key.add("data_points",points);animator.getAsJsonArray("keyframes").add(key);return this;
        }
        /** The same expression for the whole clip. */
        Clip expression(String bone,String channel,String x,String y,String z){return key(bone,channel,"linear",0,x,y,z);}
        Clip hold(String bone,double x,double y,double z){return key(bone,"rotation","linear",0,x,y,z);}
        Clip keys(String bone,String channel,String interpolation,int count,Curve x,Curve y,Curve z) {
            for(int k=0;k<=count;k++){double t=length*k/count;key(bone,channel,interpolation,t,x.at(t),y.at(t),z.at(t));}
            return this;
        }
    }
    private static JsonArray vector(double x,double y,double z){var v=new JsonArray();v.add(x);v.add(y);v.add(z);return v;}
    private static String png() {
        var image=new BufferedImage(64,32,BufferedImage.TYPE_INT_ARGB);
        for(int y=0;y<32;y++)for(int x=0;x<64;x++)image.setRGB(x,y,0xff000000|(x/4*15)<<16|(y/4*30)<<8|((x/4+y/4)%2*90+60));
        try(var out=new ByteArrayOutputStream()) {
            ImageIO.write(image,"png",out);return "data:image/png;base64,"+Base64.getEncoder().encodeToString(out.toByteArray());
        } catch(java.io.IOException failure){throw new java.io.UncheckedIOException(failure);}
    }
    /** {@code amplitude*sin(turns per second)}, late by {@code delay} degrees. */
    private static String wave(double amplitude,double turns,double delay) {
        return String.format(Locale.ROOT,"math.sin(query.anim_time*%s-%s)*%s",360*turns,delay,amplitude);
    }
    private static Curve swing(double middle,double amplitude,double turns,double delay) {
        return t->middle+amplitude*Math.sin(Math.toRadians(360*turns*t-delay));
    }
    private static final Curve ZERO=t->0d;

    private static final String[] SIDES={"left","right"};
    static String largeFlyer() {
        var rig=new Rig();
        rig.bone("rig",null,0,0,0).bone("body","rig",0,30,0).cube("body",0,30,0,14,14,20)
                .bone("hips","body",0,30,10).cube("hips",0,30,14,12,12,10).bone("chest","body",0,32,-10).cube("chest",0,32,-13,13,13,10);
        // The tail: every joint adds its error to those before it, and the tip shows the sum.
        String last="hips";
        for(int k=0;k<13;k++) {
            double z=19+k*6,width=9-k*.5;last=join(rig,"tail_"+k,last,0,30,z);
            rig.cube(last,0,30,z+3,width,width,6);
        }
        rig.bone(TAIL_TIP,last,0,30,97).cube(TAIL_TIP,0,30,100,5,5,5);
        last="chest";
        for(int k=0;k<5;k++){last=join(rig,"neck_"+k,last,0,36+k*4,-17-k*3);rig.cube(last,0,38+k*4,-19-k*3,7,6,6);}
        rig.bone("head",last,0,57,-32).cube("head",0,59,-36,9,8,10).bone("jaw","head",0,56,-34).cube("jaw",0,55,-40,7,2,10);
        for(String side:SIDES) {
            int s=side.equals("left")?1:-1;
            rig.bone("eye_"+side,"head",s*4,60,-38).cube("eye_"+side,s*4.5,60,-38,1,2,2)
                    .bone("lid_"+side,"eye_"+side,s*4,61,-38).cube("lid_"+side,s*4.6,61,-38,1,1,2)
                    .bone("horn_"+side,"head",s*3,63,-32).cube("horn_"+side,s*3,66,-29,2,6,2);
            String arm=join(rig,"wing_shoulder_"+side,"chest",s*6,38,-8);rig.cube(arm,s*9,38,-8,6,4,4);
            arm=join(rig,"wing_arm_"+side,arm,s*12,38,-8);rig.cube(arm,s*20,38,-8,16,3,3).cube(arm,s*20,38,2,16,0,18);
            arm=join(rig,"wing_forearm_"+side,arm,s*28,38,-8);rig.cube(arm,s*36,38,-8,16,2,2).cube(arm,s*36,38,2,16,0,18);
            arm=join(rig,"wing_hand_"+side,arm,s*44,38,-8);rig.cube(arm,s*46,38,-8,4,2,2);
            for(int f=0;f<4;f++) {
                String finger=arm;
                for(int j=0;j<3;j++) {
                    double x=s*(48+j*(8-f*2)),z=-8+f*3+j*f*3;finger=join(rig,"wing_finger_"+f+j+"_"+side,finger,x,38,z);
                    rig.cube(finger,x+s*3,38,z,7,1,1);if(j>0)rig.cube(finger,x+s*3,38,z+4,7,0,7);
                }
            }
            for(String limb:List.of("leg","arm")) {
                boolean leg=limb.equals("leg");double x=s*(leg?7:6),top=leg?28:30,z=leg?12:-15,drop=leg?11:7;
                String part=join(rig,limb+"_upper_"+side,leg?"hips":"chest",x,top,z);rig.cube(part,x,top-drop/2,z,leg?6:3,drop,leg?7:3);
                part=join(rig,limb+"_lower_"+side,part,x,top-drop,z);rig.cube(part,x,top-drop*1.5,z,leg?4:2,drop,leg?4:2);
                part=join(rig,limb+"_end_"+side,part,x,top-drop*2,z);rig.cube(part,x,top-drop*2-1,z-2,leg?6:3,2,leg?8:3);
                for(int c=0;c<3;c++) {
                    String claw=join(rig,limb+"_claw_"+c+"_"+side,part,x+(c-1)*2,top-drop*2-1,z-6);rig.cube(claw,x+(c-1)*2,top-drop*2-1,z-7,1,1,3);
                    if(leg){claw=join(rig,limb+"_nail_"+c+"_"+side,claw,x+(c-1)*2,top-drop*2-1,z-9);rig.cube(claw,x+(c-1)*2,top-drop*2-1,z-10,1,1,2);}
                }
            }
        }
        // Eleven plates that nothing animates, along the back.
        for(int k=0;k<11;k++) {
            String on=k<4?"body":k<7?"hips":"tail_"+(k-7);double z=k<4?-8+k*4:k<7?10+(k-4)*3:21+(k-7)*6;
            rig.bone("plate_"+k,on,0,37,z).cube("plate_"+k,0,39,z,1,5-k*.2,3);
        }
        // So many cubes that a map-resident pack has to split the model over several maps.
        for(int k=0;rig.cubes<151;k++)rig.cube(k%2==0?"chest":"hips",(k%5-2)*3,24+k%3*5,k%2==0?-10-k%4*2:10+k%4*2,3,3,3);

        var fly=rig.clip("fly",4,true);
        fly.keys("body","position","catmullrom",16,ZERO,swing(0,3,1,40),ZERO).keys("body","rotation","catmullrom",16,swing(8,3,1,90),ZERO,ZERO);
        wings(fly,16,35,1,false);life(fly,7,.5);legs(fly,true,0,0);
        var glide=rig.clip("glide",40,true);
        glide.expression("body","rotation","6+"+wave(2,.25,0),"0",wave(3,.25,60));
        stretch(glide,8,.25);life(glide,4,.25);legs(glide,true,0,0);
        var hover=rig.clip("hover",4,true);
        hover.keys("body","position","catmullrom",20,ZERO,swing(0,4,1,60),ZERO);wings(hover,20,45,1,true);life(hover,5,.5);legs(hover,true,0,0);
        var idle=rig.clip("idle",40,true);
        idle.expression("body","position","0",wave(.6,.5,0),"0");stretch(idle,3,.5);life(idle,6,.5);legs(idle,false,2,.5);
        var stand=rig.clip("stand",0,true);
        stand.expression("body","position","0",wave(.4,.25,0),"0");stretch(stand,2,.25);life(stand,4,.25);legs(stand,false,1,.25);
        var sleep=rig.clip("sleep",8,true);
        sleep.expression("body","rotation",wave(1.5,.125,0),"0","0");stretch(sleep,1,.125);life(sleep,1.5,.125);legs(sleep,true,0,0);
        var walk=rig.clip("walk",4,true);
        walk.keys("body","position","catmullrom",16,ZERO,swing(0,1,1,0),ZERO);stretch(walk,3,.5);life(walk,6,.5);stride(walk,16,25,.5);
        // Two thirds of a second in 16 steps: hardly a key is on a tick, and the feet turn back between two.
        var run=rig.clip("run",2/3d,true);
        run.keys("body","position","catmullrom",16,ZERO,swing(0,2.5,3,0),ZERO).keys("body","rotation","catmullrom",16,swing(6,4,1.5,0),ZERO,ZERO);
        for(int k=0;k<13;k++)run.keys("tail_"+k,"rotation","catmullrom",16,swing(0,2,1.5,k*20),swing(0,3,1.5,k*25),ZERO);
        run.keys(TAIL_TIP,"rotation","catmullrom",16,swing(0,5,1.5,280),ZERO,ZERO);
        neck(run,16,3,1.5);wings(run,8,6,1.5,true);stride(run,16,45,1.5);face(run);

        move(rig,"strike",3,30,50);move(rig,"cast",3,18,35);move(rig,"roar",3,12,40);move(rig,"flinch",1.5,20,25);
        return checked(rig,104,91);
    }
    private static String join(Rig rig,String name,String parent,double x,double y,double z){rig.bone(name,parent,x,y,z);return name;}
    /** Wing beats: each joint out along the wing follows the one before it. The fingers have keys or an expression. */
    private static void wings(Clip clip,int keys,double amplitude,double turns,boolean keyedFingers) {
        for(String side:SIDES) {
            int s=side.equals("left")?1:-1,joint=0;
            for(String part:List.of("wing_shoulder_","wing_arm_","wing_forearm_","wing_hand_")) {
                double size=amplitude/(1+joint*.5);
                clip.keys(part+side,"rotation","catmullrom",keys,ZERO,swing(0,size*.25,turns,30*joint+45),swing(0,s*size,turns,30*joint));joint++;
            }
            for(int f=0;f<4;f++)for(int j=0;j<3;j++)if(!keyedFingers)
                clip.expression("wing_finger_"+f+j+"_"+side,"rotation","0",wave(3,turns,90),wave(s*amplitude*.2,turns,120+25*j));
            else clip.keys("wing_finger_"+f+j+"_"+side,"rotation","catmullrom",keys,ZERO,swing(s*(f*6-9),3,turns,90),swing(0,s*amplitude*.2,turns,120+25*j));
        }
    }
    /** Wings held out that only tremble. */
    private static void stretch(Clip clip,double amplitude,double turns) {
        for(String side:SIDES) {
            int s=side.equals("left")?1:-1,joint=0;
            for(String part:List.of("wing_shoulder_","wing_arm_","wing_forearm_","wing_hand_"))
                clip.expression(part+side,"rotation","0",wave(amplitude*.3,turns,20*joint),wave(s*amplitude,turns,25*joint++));
            for(int f=0;f<4;f++)for(int j=0;j<3;j++)clip.expression("wing_finger_"+f+j+"_"+side,"rotation","0",wave(1,turns,f*20),wave(s*amplitude*.3,turns,60+j*20));
        }
    }
    /** What never stops moving: a wave down the tail, the neck, the face. No {@code math.clamp}: with one, no curve is predicted. */
    private static void life(Clip clip,double amplitude,double turns) {
        for(int k=0;k<13;k++)clip.expression("tail_"+k,"rotation",wave(amplitude*.6,turns*2,k*22),wave(amplitude,turns,k*18),"0");
        clip.expression(TAIL_TIP,"rotation",wave(amplitude,turns*2,290),"0",wave(amplitude,turns,240))
                .expression(TAIL_TIP,"scale","1+"+wave(.08,turns*4,0),"1+"+wave(.12,turns*4,40),"1");
        clip.expression("chest","rotation",wave(amplitude*.2,turns,30),"0","0");
        for(int k=0;k<5;k++)clip.expression("neck_"+k,"rotation",wave(amplitude*.4,turns,200+k*20),wave(amplitude*.3,turns,k*20),"0");
        clip.expression("head","rotation",wave(amplitude,turns,0),wave(amplitude*.5,turns,120),"0");
        face(clip);
    }
    private static void neck(Clip clip,int keys,double amplitude,double turns) {
        clip.keys("chest","rotation","catmullrom",keys,swing(0,amplitude*.3,turns,60),ZERO,ZERO);
        for(int k=0;k<5;k++)clip.keys("neck_"+k,"rotation","catmullrom",keys,swing(0,amplitude,turns,k*25),ZERO,ZERO);
        clip.keys("head","rotation","catmullrom",keys,swing(-4,amplitude,turns,140),ZERO,ZERO);
    }
    private static void face(Clip clip) {
        clip.hold("jaw",4,0,0);
        for(String side:SIDES)clip.hold("eye_"+side,0,0,0).hold("lid_"+side,2,0,0).hold("horn_"+side,0,side.equals("left")?3:-3,0);
    }
    /** Legs and arms that hang or stand. */
    private static void legs(Clip clip,boolean folded,double amplitude,double turns) {
        for(String side:SIDES)for(String limb:List.of("leg","arm")) {
            double fold=folded?35:4;
            if(amplitude==0)clip.hold(limb+"_upper_"+side,fold,0,0);else clip.expression(limb+"_upper_"+side,"rotation",wave(amplitude,turns,0),"0","0");
            clip.hold(limb+"_lower_"+side,-fold*1.5,0,0).hold(limb+"_end_"+side,fold*.7,0,0);claws(clip,limb,side);
        }
    }
    private static void claws(Clip clip,String limb,String side) {
        for(int c=0;c<3;c++) {
            clip.hold(limb+"_claw_"+c+"_"+side,0,(c-1)*12,0);
            if(limb.equals("leg"))clip.hold(limb+"_nail_"+c+"_"+side,8,0,0);
        }
    }
    private static void stride(Clip clip,int keys,double amplitude,double turns) {
        for(String side:SIDES)for(String limb:List.of("leg","arm")) {
            double phase=(side.equals("left")?0:180)+(limb.equals("leg")?0:90),size=limb.equals("leg")?amplitude:amplitude*.4;
            clip.keys(limb+"_upper_"+side,"rotation","catmullrom",keys,swing(0,size,turns,phase),ZERO,ZERO)
                    .keys(limb+"_lower_"+side,"rotation","catmullrom",keys,swing(size*.6,size*.6,turns,phase+100),ZERO,ZERO)
                    .keys(limb+"_end_"+side,"rotation","linear",keys,swing(0,size*.5,turns,phase+200),ZERO,ZERO);
            claws(clip,limb,side);
        }
    }
    /** An attack: it winds up, snaps forward with linear keys and steps, and settles where it began. */
    private static void move(Rig rig,String name,double length,double turn,double beat) {
        var clip=rig.clip(name,length,false);
        double[] times={0,.2,.35,.42,.6,1},force={0,-.6,-.7,1,.5,0};
        for(int k=0;k<times.length;k++) {
            double t=times[k]*length,f=force[k];String how=k==2||k==3?"linear":"catmullrom";
            clip.key("body","rotation",how,t,turn*f*.4,turn*f*.5,0).key("body","position",how,t,0,-3*Math.abs(f),-8*f)
                    .key("chest","rotation",how,t,turn*f*.2,0,0);
            for(int j=0;j<13;j++)clip.key("tail_"+j,"rotation",how,t,turn*f*.12,turn*f*(.25-j*.015),0);
            for(int j=0;j<5;j++)clip.key("neck_"+j,"rotation",how,t,turn*f*.3,turn*f*.1,0);
            clip.key(TAIL_TIP,"rotation",how,t,turn*f,0,0).key("head","rotation",how,t,-turn*f*.6,0,0).key("jaw","rotation",how,t,f>0?turn*f:0,0,0);
            for(String side:SIDES) {
                int s=side.equals("left")?1:-1;
                clip.key("wing_shoulder_"+side,"rotation",how,t,0,s*beat*f*.3,s*beat*f*.4).key("wing_arm_"+side,"rotation",how,t,0,0,s*beat*f*.6)
                        .key("wing_forearm_"+side,"rotation",how,t,0,s*beat*f*.5,0).key("wing_hand_"+side,"rotation",how,t,0,s*beat*f*.3,0);
                for(int f2=0;f2<4;f2++)for(int j=0;j<3;j++)clip.key("wing_finger_"+f2+j+"_"+side,"rotation",how,t,0,s*f*(f2*4-6),s*beat*f*.08);
                clip.key("arm_upper_"+side,"rotation",how,t,-turn*f*1.5,0,s*turn*f*.4).key("arm_lower_"+side,"rotation",how,t,-turn*Math.abs(f),0,0)
                        .key("leg_upper_"+side,"rotation",how,t,-turn*f*.5,0,0).key("leg_lower_"+side,"rotation",how,t,turn*Math.abs(f)*.6,0,0);
            }
        }
        for(String side:SIDES) {
            // Shut in one tick and open again in one.
            clip.key("lid_"+side,"position","step",0,0,0,0).key("lid_"+side,"position","step",length*.4,0,-1,0).key("lid_"+side,"position","step",length*.6,0,0,0);
            clip.hold("eye_"+side,0,0,0).hold("horn_"+side,0,0,0).hold("arm_end_"+side,10,0,0).hold("leg_end_"+side,0,0,0);
            claws(clip,"arm",side);claws(clip,"leg",side);
        }
    }

    /** Fifteen bones with cubes and three that only join them; the walk moves nine of them. */
    static String proceduralWalker() {
        var rig=new Rig();
        rig.bone("walker",null,0,0,0).bone("body","walker",0,6,0).bone("torso","body",0,6,0).cube("torso",0,7,0,8,6,11)
                .bone("pack","torso",0,10,1).cube("pack",0,13,2,7,6,7).cube("pack",0,17,2,4,3,4)
                .bone("head","torso",0,8,-5).cube("head",0,9,-9,8,7,7).bone("jaw","head",0,6,-7).cube("jaw",0,5.5,-9,6,1,6).bone("eyes","head",0,9,-12)
                .bone("tail","torso",0,8,5).cube("tail",0,8,8,2,2,6);
        for(String side:SIDES) {
            int s=side.equals("left")?1:-1;
            rig.bone("eye_"+side,"eyes",s*3,9,-12.5).cube("eye_"+side,s*3,9,-12.6,2,2,.4).bone("lid_"+side,"eye_"+side,s*3,10,-12.7).cube("lid_"+side,s*3,10,-12.9,2,1,.2)
                    .bone("ear_"+side,"head",s*3,12,-7).cube("ear_"+side,s*3,14,-7,2,3,1)
                    .bone("leg_front_"+side,"body",s*3,5,-4).cube("leg_front_"+side,s*3,2.5,-4,3,5,3)
                    .bone("leg_back_"+side,"body",s*3,5,4).cube("leg_back_"+side,s*3,2.5,4,3,5,3);
        }
        var walk=rig.clip("walk",0,true);
        walk.expression("body","position","0",wave(.4,2,60),"0").expression("torso","rotation",wave(2,2,0),"0",wave(3,1,0))
                .expression("pack","rotation","2+"+wave(3,2,120),"0",wave(2,1,60)).expression("head","rotation",wave(3,2,200),wave(4,1,30),"0")
                .expression("tail","rotation","0",wave(12,1,90),"0");
        for(String leg:List.of("front_left","front_right","back_left","back_right")) {
            double phase=leg.equals("front_left") || leg.equals("back_right")?0:180;
            walk.expression("leg_"+leg,"rotation",wave(30,1,phase),"0","0")
                    .expression("leg_"+leg,"position","0","math.clamp("+wave(2,1,phase+90)+",0,1)","0");
        }
        return checked(rig,18,9);
    }
    /** A body with arms of five joints, all of which wave at once. */
    static String busy(int bones) {
        var rig=new Rig();rig.bone("body",null,0,20,0).cube("body",0,20,0,8,8,8);String last="body";
        for(int k=1;k<bones;k++) {
            int arm=(k-1)/5,joint=(k-1)%5;double a=2*Math.PI*arm*5/(bones-1),r=5+joint*4;
            last=join(rig,"arm_"+arm+"_"+joint,joint==0?"body":last,Math.cos(a)*r,20,Math.sin(a)*r);
            rig.cube(last,Math.cos(a)*(r+2),20,Math.sin(a)*(r+2),3,3,3);
        }
        for(String name:List.of("wave","thrash")) {
            var clip=rig.clip(name,2,true);double size=name.equals("wave")?8:22,turns=name.equals("wave")?.5:1.5;int k=0;
            for(String bone:rig.bones.keySet()) {
                clip.keys(bone,"rotation","catmullrom",16,swing(1,size,turns,k*37),swing(-2,size*.8,turns,k*53+20),swing(1,size*.6,turns,k*71+45));k++;
            }
        }
        return checked(rig,bones,bones);
    }
    private static String checked(Rig rig,int bones,int animated) {
        var moving=new HashSet<String>();for(var clip:rig.animations)moving.addAll(clip.getAsJsonObject().getAsJsonObject("animators").keySet());
        if(rig.bones.size()!=bones || moving.size()!=animated)
            throw new AssertionError("The rig animates "+moving.size()+" of "+rig.bones.size()+" bones instead of "+animated+" of "+bones);
        return rig.json();
    }
}
