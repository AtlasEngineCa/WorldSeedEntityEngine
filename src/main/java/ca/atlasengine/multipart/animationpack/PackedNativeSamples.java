package ca.atlasengine.multipart.animationpack;

import java.util.List;

/** Lossless fixed21 sample packing. No change to quantization or fitted curves. */
final class PackedNativeSamples {
    static int mode(int[] v,boolean constant) {
        if(constant)return 1;
        int a=v[0],p=(2*a+v[3]+1)/3,q=(a+2*v[3]+1)/3;
        if(v[1]==p && v[2]==q)return 7;
        if(fits(v[1]-a,64) && fits(v[2]-a,64) && fits(v[3]-a,64))return 3;
        if(fits(v[1]-p,4) && fits(v[2]-q,4))return 5;
        if(fits(v[1]-p,64) && fits(v[2]-q,64))return 6;
        if(fits(v[1]-a,8192) && fits(v[2]-a,8192) && fits(v[3]-a,8192))return 4;
        return 2;
    }
    /** Appends the samples of every channel that is not null; returns their modes, three bits each. */
    static int packBone(int[][] values,List<Byte> out,byte[] palette) {
        int modes=0;boolean narrow=true;
        for(int c=0;c<9;c++)if(values[c]!=null) {
            var v=values[c];int mode=mode(v,v[0]==v[1] && v[0]==v[2] && v[0]==v[3]);modes|=mode<<(c*3);
            if(mode>=5 && !fits(v[3]-v[0],8192))narrow=false;
        }
        for(int c=0;c<9;c++)if(values[c]!=null)writeSamples(values[c],modes>>>(c*3)&7,narrow,out,palette);
        return modes|(narrow?1<<27:0);
    }
    static void writeSamples(int[] v,int mode,boolean narrow,List<Byte> out,byte[] palette) {
        appendDigits(out,v[0],3,palette);
        if(mode==2){for(int i=1;i<4;i++)appendDigits(out,v[i],3,palette);}
        else if(mode==3 || mode==4){int width=mode==3?1:2,bias=1<<(width*7-1);for(int i=1;i<4;i++)appendDigits(out,v[i]-v[0]+bias,width,palette);}
        else if(mode>=5) {
            appendDigits(out,narrow?v[3]-v[0]+8192:v[3],narrow?2:3,palette);
            int p=(2*v[0]+v[3]+1)/3,q=(v[0]+2*v[3]+1)/3;
            if(mode==5)appendDigits(out,(v[1]-p+4)|((v[2]-q+4)<<3),1,palette);
            else if(mode==6){appendDigits(out,v[1]-p+64,1,palette);appendDigits(out,v[2]-q+64,1,palette);}
        }
    }
    private static boolean fits(int value,int bias){return value>=-bias && value<bias;}
    /** Appends little-endian base-128 palette digits; shared by every list-built native payload. */
    static void appendDigits(List<Byte> out,int value,int width,byte[] palette){for(int i=0;i<width;i++)out.add(palette[value>>>(i*7)&127]);}
    /** The same digits written in place. */
    static void writeDigits(byte[] bytes,int offset,int width,long value,byte[] palette){for(int i=0;i<width;i++)bytes[offset+i]=palette[(int)(value>>>(i*7))&127];}
}
