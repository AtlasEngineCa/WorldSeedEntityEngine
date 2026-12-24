package ca.atlasengine.multipart.animationpack;

import java.util.*;

/** Quantized local-channel knots. Time uses unsigned14, endpoints are implicit0/1. */
record NativePiecewiseChannel(int[] times,int[] values,double[] steps) {
    NativePiecewiseChannel(int[] times,int[] values){this(times,values,null);}
    static NativePiecewiseChannel stepped(double[] times,int[] values) {
        if(times.length+1!=values.length || values.length>127)throw new IllegalArgumentException("Step dimensions");
        return new NativePiecewiseChannel(new int[]{0},values,times);
    }
    // ---- As bytes, for CurveFile ----
    void write(java.io.DataOutput out,int identity) throws java.io.IOException {
        writeNumber(out,times.length<<1|(stepped()?1:0));writeNumber(out,values.length);
        int last=0;for(int time:times){writeNumber(out,time-last);last=time;}
        last=identity;for(int value:values){writeNumber(out,unsigned(value-last));last=value;}
        if(stepped())for(double step:steps)out.writeDouble(step);
    }
    static NativePiecewiseChannel read(java.io.DataInput in,int identity) throws java.io.IOException {
        int number=readNumber(in),count=readNumber(in);
        boolean stepped=(number&1)!=0;int[] times=new int[size(number>>>1)],values=new int[size(count)];
        if(values.length==0 || (stepped?times.length!=1:times.length!=0?times.length!=values.length:values.length!=4))throw new java.io.IOException("Not a channel");
        int last=0;for(int i=0;i<times.length;i++){times[i]=last+=readNumber(in);if(last<0 || last>END)throw new java.io.IOException("Not a time");}
        last=identity;for(int i=0;i<values.length;i++)values[i]=last=fixed(last+signed(readNumber(in)));
        double[] steps=stepped?new double[values.length-1]:null;
        if(stepped)for(int i=0;i<steps.length;i++)steps[i]=in.readDouble();
        return new NativePiecewiseChannel(times,values,steps);
    }
    private static int size(int count) throws java.io.IOException {if(count<0 || count>127)throw new java.io.IOException("Not a channel");return count;}
    static int fixed(int value) throws java.io.IOException {if(value<0 || value>=2097152)throw new java.io.IOException("Not a fixed21");return value;}
    static int unsigned(int value){return value<<1^value>>31;}
    static int signed(int value){return value>>>1^-(value&1);}
    /** Seven bits a byte, the lowest first. */
    static void writeNumber(java.io.DataOutput out,int value) throws java.io.IOException {
        for(;(value&~127)!=0;value>>>=7)out.writeByte(value&127|128);
        out.writeByte(value);
    }
    static int readNumber(java.io.DataInput in) throws java.io.IOException {
        int value=0;
        for(int shift=0;shift<35;shift+=7){int next=in.readByte();value|=(next&127)<<shift;if(next>=0)return value;}
        throw new java.io.IOException("Not a number");
    }
    boolean stepped(){return steps!=null;}
    /** Four samples, like a window without knots. */
    boolean cubic(){return times.length==0;}
    /** The first representable float at or after an authored event: the shader then selects the
     * same side of it as the source at every representable phase. */
    private static float threshold(double step) {
        float threshold=(float)step;return threshold<step?Math.nextUp(threshold):threshold;
    }
    private static double decode(int fixed){return (fixed-1048576)/16384d;}
    /** Weights of four evenly spaced samples of a cubic at {@code t} of its span. */
    static double[] cubicWeights(double t) {
        return new double[]{-4.5*(t-1d/3)*(t-2d/3)*(t-1),13.5*t*(t-2d/3)*(t-1),-13.5*t*(t-1d/3)*(t-1),4.5*t*(t-1d/3)*(t-2d/3)};
    }
    /** Largest magnitude of the cubic through four samples: the hull of its Bezier control points. */
    static double cubicBound(double a,double b,double c,double d) {
        return Math.max(Math.max(Math.abs(a),Math.abs(d)),Math.max(Math.abs((-5*a+18*b-9*c+2*d)/6),Math.abs((2*a-9*b+18*c-5*d)/6)));
    }
    static final int END=16383;
    static NativePiecewiseChannel simplify(int[] times,int[] values,int tolerance) {
        boolean[] keep=new boolean[times.length];keep[0]=keep[keep.length-1]=true;
        split(times,values,0,times.length-1,tolerance,keep);
        int count=0;for(boolean k:keep)if(k)count++;
        int[] t=new int[count],v=new int[count];int j=0;
        for(int i=0;i<keep.length;i++)if(keep[i]){t[j]=times[i];v[j++]=values[i];}
        if(count==2 && v[0]==v[1])return new NativePiecewiseChannel(new int[]{0},new int[]{v[0]});
        return new NativePiecewiseChannel(t,v);
    }
    private static void split(int[] t,int[] v,int first,int last,int tolerance,boolean[] keep) {
        double worst=tolerance;int at=-1;
        for(int i=first+1;i<last;i++) {
            double predicted=v[first]+(v[last]-v[first])*(t[i]-t[first])/(double)(t[last]-t[first]);
            double error=Math.abs(predicted-v[i]);if(error>worst){worst=error;at=i;}
        }
        if(at>=0){keep[at]=true;split(t,v,first,at,tolerance,keep);split(t,v,at,last,tolerance,keep);}
    }
    /** The furthest a cubic is from the reference at any of the times its {@link #cubicWeights} are given for. */
    static double cubicError(int[] cubic,double[][] weights,int[] reference) {
        double worst=0;
        for(int i=0;i<weights.length;i++) {
            double value=0;for(int k=0;k<4;k++)value+=weights[i][k]*decode(cubic[k]);
            worst=Math.max(worst,Math.abs(value*16384+1048576-reference[i]));
        }
        return worst;
    }
    static NativePiecewiseChannel preferCubic(NativePiecewiseChannel knots,int[] cubic) {
        var candidate=new NativePiecewiseChannel(new int[0],cubic);
        byte[] palette=new byte[128];var a=new ArrayList<Byte>();var b=new ArrayList<Byte>();candidate.encode(a,palette);knots.encode(b,palette);
        return a.size()<b.size()?candidate:knots;
    }
    int[] packedValues() {
        if(stepped())return null;
        if(cubic())return values;
        if(values.length==1)return new int[]{values[0],values[0],values[0],values[0]};
        if(values.length==2)return new int[]{values[0],(2*values[0]+values[1]+1)/3,(values[0]+2*values[1]+1)/3,values[1]};
        return null;
    }
    NativePiecewiseChannel normalized(){return !stepped() && !cubic() && values.length==2?new NativePiecewiseChannel(new int[0],packedValues()):this;}
    double evaluate(double time){return evaluate(time,0);}
    /** @param band how long before and after a step the shader shows its midpoint */
    double evaluate(double time,double band) {
        if(stepped()) {
            int i=0;
            for(;i<steps.length;i++) {
                if(band==0){if(time<steps[i])break;continue;}
                float threshold=threshold(steps[i]);
                if(time<threshold-band)break;
                if(time<threshold+band)return (decode(values[i])+decode(values[i+1]))/2;
            }
            return decode(values[i]);
        }
        double t=Math.clamp(time,0,1);
        if(cubic()) {
            double[] w=cubicWeights(t);double value=0;
            for(int i=0;i<4;i++)value+=w[i]*decode(values[i]);
            return value;
        }
        double at=t*END;
        for(int i=1;i<times.length;i++)if(at<=times[i]) {
            double fraction=(at-times[i-1])/(times[i]-times[i-1]);
            return (values[i-1]+(values[i]-values[i-1])*fraction-1048576)/16384d;
        }
        return decode(values[values.length-1]);
    }
    double bound() {
        if(cubic())return cubicBound(decode(values[0]),decode(values[1]),decode(values[2]),decode(values[3]));
        double result=0;for(int v:values)result=Math.max(result,Math.abs(decode(v)));return result;
    }
    boolean identity(int channel){return values.length==1 && values[0]==RuntimePoseWindow.fixedIdentity(channel);}
    void encode(List<Byte> out,byte[] palette) {
        if(stepped()) {
            out.add(palette[0]);out.add(palette[values.length]);PackedNativeSamples.appendDigits(out,values[0],3,palette);
            for(int i=0;i<steps.length;i++) {
                PackedNativeSamples.appendDigits(out,Float.floatToRawIntBits(threshold(steps[i])),5,palette);PackedNativeSamples.appendDigits(out,values[i+1],3,palette);
            }
            return;
        }
        if(cubic()) {
            int mode=PackedNativeSamples.mode(values,values[0]==values[1] && values[0]==values[2] && values[0]==values[3]);
            boolean narrow=mode>=5 && values[3]-values[0]>=-8192 && values[3]-values[0]<8192;
            out.add(palette[0]);out.add(palette[mode|(narrow?8:0)]);PackedNativeSamples.writeSamples(values,mode,narrow,out,palette);return;
        }
        if(values.length>127)throw new UnsupportedOperationException("Piecewise channel exceeds knot capacity");
        out.add(palette[values.length]);
        for(int i=0;i<values.length;i++) {
            if(i>0 && i<values.length-1)PackedNativeSamples.appendDigits(out,times[i],2,palette);
            PackedNativeSamples.appendDigits(out,values[i],3,palette);
        }
    }
}
