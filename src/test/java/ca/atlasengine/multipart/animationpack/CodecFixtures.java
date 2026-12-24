package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.*;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl.LocalPose;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;

import java.util.*;
import java.util.function.DoubleFunction;
import java.util.stream.IntStream;

/** Rigs, definitions and a decoder of the map format that shares no code with the encoder. */
final class CodecFixtures {
    static final byte[] PALETTE=new byte[128];static {for(int i=0;i<128;i++)PALETTE[i]=(byte)(53*i+7);}
    static final PoseSnapshot.Root ROOT=new PoseSnapshot.Root(Vec.ZERO,Vec.ZERO,new Quaternion(0,0,0,1),1);
    /** One bone, moved along X by {@link #pose(double, double)}. */
    static final List<RuntimePoseWindow.Bone> BONE=List.of(new RuntimePoseWindow.Bone("bone",null,Vec.ZERO,List.of(Vec.ZERO)));
    private CodecFixtures() {}

    static PoseSnapshot pose(double translation,double rootX) {
        return single(new Vec(translation,0,0),new PoseSnapshot.Root(new Vec(rootX,0,0),Vec.ZERO,ROOT.rotation(),1));
    }
    static PoseSnapshot single(Point translation,PoseSnapshot.Root root) {
        return PoseSnapshot.compose(Map.of("bone",new LocalPose(translation,Vec.ZERO,Vec.ONE,Vec.ZERO)),Map.of(),root);
    }
    /** A binary tree of bones. */
    static List<RuntimePoseWindow.Bone> bones(int count) {
        return IntStream.range(0,count).mapToObj(i->new RuntimePoseWindow.Bone("b"+i,i==0?null:"b"+((i-1)/2),Vec.ZERO,List.of(Vec.ONE,Vec.ONE.neg()))).toList();
    }
    /** Every channel of bone {@code i} moves by {@code t*strength(i)}. */
    static PoseSnapshot pose(List<RuntimePoseWindow.Bone> bones,double t,java.util.function.IntToDoubleFunction strength) {
        var locals=new LinkedHashMap<String,LocalPose>();var parents=new HashMap<String,String>();
        for(int i=0;i<bones.size();i++) {
            var b=bones.get(i);double v=t*strength.applyAsDouble(i);
            locals.put(b.name(),new LocalPose(new Vec(v*.01,v*.02,v*.03),new Vec(v*2,v*3,v*4),new Vec(1+v*.001,1+v*.002,1+v*.003),b.pivot()));
            if(b.parent()!=null)parents.put(b.name(),b.parent());
        }
        return PoseSnapshot.compose(locals,parents,ROOT);
    }

    static RuntimePoseDefinition definition(List<RuntimePoseWindow.Bone> bones) {
        return definition(bones,RuntimePoseTransport.MAP_BYTES,NativePoseStream.DENSE_SLOT_BYTES,6,7,List.of());
    }
    static RuntimePoseDefinition definition(List<RuntimePoseWindow.Bone> bones,int band,int slot,int exponent,int geometryId,List<String> expressions) {
        var offsets=new HashMap<String,Point>();
        for(var bone:bones)offsets.put(bone.name(),Vec.ZERO);
        return new RuntimePoseDefinition("test",1,bones,offsets,PALETTE,1024,expressions,4,exponent,geometryId,band,slot,null,0,List.of(),false);
    }
    static NativePoseStream stream(List<RuntimePoseWindow.Bone> bones,PoseSnapshot initial) {
        return new NativePoseStream(definition(bones),initial,null);
    }

    static int number(byte[] bytes,int at,int count) {
        int value=0;
        for(int i=0;i<count;i++) {
            int digit=0;while(digit<128 && PALETTE[digit]!=bytes[at+i])digit++;
            if(digit==128)throw new AssertionError("Not a palette digit at "+(at+i));
            value|=digit<<(7*i);
        }
        return value;
    }
    /** The nine channels of a bone in shader units, as the pose has them. */
    static double[] channels(PoseSnapshot pose,String bone) {
        var p=pose.local(bone);double degree=(float)Math.PI/180f;
        return new double[]{p.translation().x()/4,p.translation().y()/4,p.translation().z()/4,
                p.rotation().x()*degree,p.rotation().y()*degree,p.rotation().z()*degree,p.scale().x(),p.scale().y(),p.scale().z()};
    }
    /** The same as the map bytes describe them, {@code phase} of the way through the window. */
    static double[] decode(NativePoseEncoder.Motion motion,int bone,double phase) {
        byte[] bytes=motion.bytes();int format=motion.format(),count=number(bytes,36,2);
        double[] result={0,0,0,0,0,0,1,1,1};
        int at=payload(bytes,format,count,bone);
        if(at==0)return result;
        int modes,mask=0;
        if(format==35) {
            int tag=number(bytes,at++,1);modes=tableModes(bytes,38+count*2,tag&63);
            if((tag&64)!=0){mask=number(bytes,at,2);at+=2;}
        } else {
            modes=number(bytes,at,4);at+=4;
            if(format==31){mask=number(bytes,at,2);at+=2;}
        }
        boolean narrow=(modes&(1<<27))!=0;
        for(int c=0;c<9;c++) {
            int mode=modes>>>(c*3)&7;
            if(mode==0)continue;
            int[] v=samples(bytes,at,mode,narrow);at+=sampleBytes(mode,narrow);
            result[c]=0;
            for(int i=0;i<4;i++) {
                double weight=1;for(int j=0;j<4;j++)if(j!=i)weight*=(phase*3-j)/(i-j);
                result[c]+=weight*value(v[i]);
            }
        }
        for(int c=0;c<9;c++)if((mask&(1<<c))!=0) {
            int knots=number(bytes,at++,1);
            if(knots==0) {
                int steps=number(bytes,at++,1);result[c]=value(number(bytes,at,3));at+=3;
                for(int i=1;i<steps;i++,at+=8)if((float)phase>=Float.intBitsToFloat(number(bytes,at,5)))result[c]=value(number(bytes,at+5,3));
                continue;
            }
            double time=0,from=value(number(bytes,at,3));at+=3;result[c]=from;
            for(int i=1;i<knots;i++) {
                double next=1;
                if(i<knots-1){next=number(bytes,at,2)/16383d;at+=2;}
                double to=value(number(bytes,at,3));at+=3;
                if(phase>=time)result[c]=from+(to-from)*(phase-time)/(next-time);
                time=next;from=to;
            }
        }
        return result;
    }
    private static double value(int fixed){return (fixed-1048576)/16384d;}
    private static int payload(byte[] bytes,int format,int count,int bone) {
        if(format>=23)return number(bytes,38+bone*2,2);
        for(int i=0;i<count;i++) {
            if(format==15) {
                int entry=38+i*6;
                if(bone>=number(bytes,entry,2) && bone<=number(bytes,entry+2,2))return number(bytes,entry+4,2);
            } else if(number(bytes,38+i*3,2)==bone)return number(bytes,38+count*3+number(bytes,40+i*3,1)*2,2);
        }
        return 0;
    }
    private static int tableModes(byte[] bytes,int table,int id) {
        int count=number(bytes,table,1),highs=number(bytes,table+1,1);
        if(highs==0)return number(bytes,table+2+id*4,4);
        int bits=highs<=2?1:highs<=4?2:3,perDigit=7/bits;
        int high=(number(bytes,table+2+highs+id/perDigit,1)>>((id%perDigit)*bits))&((1<<bits)-1);
        return number(bytes,table+2+highs+(count+perDigit-1)/perDigit+id*3,3)|(number(bytes,table+2+high,1)<<21);
    }
    static int sampleBytes(int mode,boolean narrow){return new int[]{0,3,12,6,9,7,8,6}[mode]-(narrow && mode>=5?1:0);}
    static int[] samples(byte[] bytes,int at,int mode,boolean narrow) {
        int a=number(bytes,at,3);int[] v={a,a,a,a};
        switch(mode) {
            case 2 -> {for(int i=1;i<4;i++)v[i]=number(bytes,at+i*3,3);}
            case 3,4 -> {int w=mode-2;for(int i=1;i<4;i++)v[i]=a+number(bytes,at+3+(i-1)*w,w)-(1<<(w*7-1));}
            case 5,6,7 -> {
                v[3]=narrow?a+number(bytes,at+3,2)-8192:number(bytes,at+3,3);
                v[1]=(int)Math.round((2d*a+v[3])/3);v[2]=(int)Math.round((a+2d*v[3])/3);
                int offset=at+(narrow?5:6);
                if(mode==5){int residual=number(bytes,offset,1);v[1]+=(residual&7)-4;v[2]+=(residual>>3)-4;}
                else if(mode==6){v[1]+=number(bytes,offset,1)-64;v[2]+=number(bytes,offset+1,1)-64;}
            }
        }
        return v;
    }
    /** Largest error against the source at times the fitter did not choose. */
    static RuntimePoseWindow.Error worst(List<RuntimePoseWindow.Bone> bones,RuntimePoseWindow window,DoubleFunction<PoseSnapshot> source,int samples) {
        var worst=new RuntimePoseWindow.Error(0,0);
        for(int i=0;i<=samples;i++) {
            double at=Math.min(window.duration()-1e-7,window.duration()*i/(double)samples);
            worst=worst.worst(RuntimePoseWindow.spatialError(bones,source.apply(at),window.pose(at)));
        }
        return worst;
    }
}
