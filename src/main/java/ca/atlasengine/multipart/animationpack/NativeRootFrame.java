package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import ca.atlasengine.multipart.Quaternion;
import ca.atlasengine.multipart.model_bones.PoseSnapshot;

/** Root affine relative to the pinned native carrier and compiled Y-180 geometry. */
final class NativeRootFrame {
    static final class TranslationRange extends UnsupportedOperationException {
        TranslationRange(){super("Native root exceeds negotiated translation range");}
    }
    /** Position, rotation and scale; three digits each. */
    static final int VALUES=8, MAX_TRANSLATION_EXPONENT=6;
    static final Quaternion BASE=new Quaternion(0,-1,0,0);
    private final double[] values;
    private final int translationExponent;
    private final Quaternion rotation;
    private NativeRootFrame(double[] values,int translationExponent) {
        this.translationExponent=translationExponent;this.values=values;
        for(double value:values)if(!Double.isFinite(value))throw new UnsupportedOperationException("Nonfinite native root");
        if(Math.abs(values[7])<1d/256)throw new UnsupportedOperationException("Native root scale is ill-conditioned");
        rotation=unit(new Quaternion(values[3],values[4],values[5],values[6]));
    }
    static NativeRootFrame from(PoseSnapshot.Root root,Point anchor,double compiledScale) {
        Quaternion rotation=unit(root.rotation());
        Point translation=root.pivot().sub(rotation.transform(root.pivot())).mul(root.scale()/4).add(root.position()).sub(anchor);
        Quaternion relative=rotation.multiply(new Quaternion(0,1,0,0));
        return new NativeRootFrame(new double[]{translation.x(),translation.y(),translation.z(),relative.x(),relative.y(),relative.z(),relative.w(),root.scale()/compiledScale},0);
    }
    /** What the map holds: every value rounded to its digits, the position at the finest scale it fits. */
    NativeRootFrame quantized(int maximumExponent) {
        int exponent=0;
        while(!translationsFit(exponent))if(++exponent>maximumExponent)throw new TranslationRange();
        double[] quantized=new double[VALUES];
        for(int i=0;i<VALUES;i++){int at=i<3?exponent:0;quantized[i]=(fixed(values[i],at)-1048576)/precision(at);}
        return new NativeRootFrame(quantized,exponent);
    }
    int translationExponent(){return translationExponent;}
    private boolean translationsFit(int exponent) {
        for(int i=0;i<3;i++) {
            double fixed=Math.rint(values[i]*precision(exponent))+1048576;
            if(fixed<0 || fixed>=2097152)return false;
        }
        return true;
    }
    static NativeRootFrame interpolate(NativeRootFrame a,NativeRootFrame b,double t) {
        double[] values=new double[VALUES];for(int i=0;i<3;i++)values[i]=a.values[i]*(1-t)+b.values[i]*t;
        Quaternion q=slerp(a.rotation,b.rotation,t);values[3]=q.x();values[4]=q.y();values[5]=q.z();values[6]=q.w();
        values[7]=a.values[7]*(1-t)+b.values[7]*t;return new NativeRootFrame(values,0);
    }
    boolean sameValues(NativeRootFrame other) {
        for(int i=0;i<VALUES;i++)if(Math.abs(values[i]-other.values[i])>1e-14)return false;return true;
    }
    /** Frobenius-norm bound on affine error over a ball in compiled world units. */
    double errorBound(NativeRootFrame other,double radius) {
        double matrix=0;
        for(var axis:new Vec[]{new Vec(1,0,0),new Vec(0,1,0),new Vec(0,0,1)})
            matrix+=rotation.transform(axis).mul(values[7]).distanceSquared(other.rotation.transform(axis).mul(other.values[7]));
        return new Vec(values[0],values[1],values[2]).distance(other.values[0],other.values[1],other.values[2])+Math.sqrt(matrix)*radius;
    }
    PoseSnapshot.Root root(Point anchor,double compiledScale) {
        return new PoseSnapshot.Root(anchor.add(values[0],values[1],values[2]),Vec.ZERO,rotation.multiply(BASE),compiledScale*values[7]);
    }
    void encode(byte[] bytes,int offset,byte[] palette) {
        for(int i=0;i<VALUES;i++)PackedNativeSamples.writeDigits(bytes,offset+i*3,3,fixed(values[i],i<3?translationExponent:0),palette);
    }
    private static double precision(int exponent) {return Math.scalb(16384d,-exponent);}
    private static int fixed(double value,int exponent) {
        double fixed=Math.rint(value*precision(exponent))+1048576;
        if(fixed<0||fixed>=2097152)throw new UnsupportedOperationException("Native root exceeds fixed21 range");
        return (int)fixed;
    }
    static Quaternion unit(Quaternion q) {
        double length=Math.sqrt(q.x()*q.x()+q.y()*q.y()+q.z()*q.z()+q.w()*q.w());
        if(!Double.isFinite(length)||length<1e-9)throw new UnsupportedOperationException("Native root quaternion is ill-conditioned");
        return new Quaternion(q.x()/length,q.y()/length,q.z()/length,q.w()/length);
    }
    private static Quaternion slerp(Quaternion a,Quaternion b,double t) {
        double dot=a.x()*b.x()+a.y()*b.y()+a.z()*b.z()+a.w()*b.w();
        if(dot<0){b=new Quaternion(-b.x(),-b.y(),-b.z(),-b.w());dot=-dot;}
        double x=1-t,y=t;
        if(dot<.9995){double angle=Math.acos(Math.clamp(dot,-1,1)),s=Math.sin(angle);x=Math.sin((1-t)*angle)/s;y=Math.sin(t*angle)/s;}
        return unit(new Quaternion(a.x()*x+b.x()*y,a.y()*x+b.y()*y,a.z()*x+b.z()*y,a.w()*x+b.w()*y));
    }
}
