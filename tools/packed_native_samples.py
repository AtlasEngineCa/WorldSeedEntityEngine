"""Lossless sample codec formats 15–26; range/point, unbounded/bounded, legacy/dense."""
def shader(source):
    source=source.replace('digit(31)==14 ||','digit(31)==14 || digit(31)==16 || digit(31)==18 || digit(31)==20 || digit(31)==22 || digit(31)==24 || digit(31)==26 ||')
    source=source.replace('digit(header+31)<=14','digit(header+31)<=26')
    source=source.replace('if(digit(header+31)>=11){','if((digit(header+31)>=11 && digit(header+31)<=14) || digit(header+31)>=19){')
    source=source.replace('currentFormat<=14','currentFormat<=26')
    source=source.replace('format==13 || format==14){','format==13 || format==14 || format==17 || format==18 || format==21 || format==22 || format==25 || format==26){')
    source=source.replace('    int count=high;','''    int count=high;
    if(digit(header+31)>=23){
        if(bone>=count)return -1;
        int at=header+38+bone*2,offset=digit(at)|(digit(at+1)<<7);
        return offset==0?-1:header+offset;
    }''')
    helpers='''

int packedModeBits=0;
const int packedSampleBytes[8]=int[](0,3,12,6,9,7,8,6);
int packedInteger(int at,int width){
    int result=0;
    for(int i=0;i<3;i++){if(i>=width)break;result|=digit(at+i)<<(i*7);}
    return result;
}
float packedChannel(int channel,vec4 weights){
    int mode=(packedModeBits>>(channel*3))&7;
    if(mode==0)return channel>=6?1.0:0.0;
    int at=indexedPayload+4,narrow=(packedModeBits>>27)&1;
    for(int c=0;c<9;c++){if(c>=channel)break;int prior=(packedModeBits>>(c*3))&7;at+=packedSampleBytes[prior]-(prior>=5?narrow:0);}
    int a=packedInteger(at,3);ivec4 v=ivec4(a);
    if(mode==2)v=ivec4(a,packedInteger(at+3,3),packedInteger(at+6,3),packedInteger(at+9,3));
    else if(mode==3 || mode==4){
        int width=mode==3?1:2,bias=1<<(width*7-1);
        v.y=a+packedInteger(at+3,width)-bias;
        v.z=a+packedInteger(at+3+width,width)-bias;
        v.w=a+packedInteger(at+3+width*2,width)-bias;
    } else if(mode>=5){
        int d=narrow==1?a+packedInteger(at+3,2)-8192:packedInteger(at+3,3);v=ivec4(a,(2*a+d+1)/3,(a+2*d+1)/3,d);
        if(mode==5){int residual=digit(at+6-narrow);v.y+=(residual&7)-4;v.z+=((residual>>3)&7)-4;}
        else if(mode==6){v.y+=digit(at+6-narrow)-64;v.z+=digit(at+7-narrow)-64;}
    }
    return dot(weights,(vec4(v)-1048576.0)/16384.0);
}
'''
    source=source.replace('float mapChannel(',helpers+'float mapChannel(',1)
    source=source.replace('    int format=digit(header+31);','    int format=digit(header+31);\n    if(format>=15 && format<=26)return indexedPayload<0?(channel>=6?1.0:0.0):packedChannel(channel,weights);',1)
    needle='indexedPayload=currentFormat>=7 && currentFormat<=26?mapIndexedPayload(chosen*mapStride,current):-1;'
    assert needle in source
    source=source.replace(needle,needle+'\n        packedModeBits=currentFormat>=15 && indexedPayload>=0?(digit(indexedPayload)|(digit(indexedPayload+1)<<7)|(digit(indexedPayload+2)<<14)|(digit(indexedPayload+3)<<21)):0;')
    return source
