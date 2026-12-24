"""Negotiated lossless scalar dictionary (formats 39–42). Apply after piecewise support."""

def shader(source):
    for needle in ['digit(31)==38 ||', 'currentFormat<=38', 'int count=high;', 'float mapChannel(']:
        if needle not in source:
            raise ValueError(f'Shared channels need the complete packed/piecewise decoder: {needle}')
    source = source.replace('digit(31)==38 ||', 'digit(31)==38 || digit(31)==40 || digit(31)==42 ||')
    source = source.replace('digit(header+31)<=38', 'digit(header+31)<=42')
    # Only extend the indexed-directory selector; piecewise dispatch stays 31–38.
    source = source.replace('indexedPayload=currentFormat>=7 && currentFormat<=38?',
                            'indexedPayload=currentFormat>=7 && currentFormat<=42?')
    source = source.replace('format==37 || format==38){',
                            'format==37 || format==38 || format==41 || format==42){')
    source = source.replace('int count=high;', '''int count=high;
    if(digit(header+31)>=39){
        int channels=digit(header+38)|(digit(header+39)<<7),width=channels<=128?1:2;
        return bone>=count?-1:header+40+bone*9*width;
    }''', 1)
    helpers = '''
float sharedNativeChannel(int header,int channel,vec4 weights){
    if(indexedPayload<0)return channel>=6?1.0:0.0;
    int count=packedInteger(header+36,2),channels=packedInteger(header+38,2);
    int width=channels<=128?1:2,id=packedInteger(indexedPayload+channel*width,width);
    int table=header+40+count*9*width;
    int at=header+packedInteger(table+id*2,2),descriptor=digit(at++);
    int mode=descriptor&7,narrow=(descriptor>>3)&1;
    int a=packedInteger(at,3);ivec4 v=ivec4(a);
    if(mode==2)v=ivec4(a,packedInteger(at+3,3),packedInteger(at+6,3),packedInteger(at+9,3));
    else if(mode==3 || mode==4){
        int w=mode==3?1:2,bias=1<<(w*7-1);
        v.y=a+packedInteger(at+3,w)-bias;
        v.z=a+packedInteger(at+3+w,w)-bias;
        v.w=a+packedInteger(at+3+w*2,w)-bias;
    }else if(mode>=5){
        int d=narrow==1?a+packedInteger(at+3,2)-8192:packedInteger(at+3,3);
        v=ivec4(a,(2*a+d+1)/3,(a+2*d+1)/3,d);
        if(mode==5){int r=digit(at+6-narrow);v.y+=(r&7)-4;v.z+=((r>>3)&7)-4;}
        else if(mode==6){v.y+=digit(at+6-narrow)-64;v.z+=digit(at+7-narrow)-64;}
    }
    return dot(weights,(vec4(v)-1048576.0)/16384.0);
}
'''
    source = source.replace('float mapChannel(', helpers+'float mapChannel(', 1)
    source = source.replace('    int format=digit(header+31);',
                            '    int format=digit(header+31);\n    if(format>=39 && format<=42)return sharedNativeChannel(header,channel,weights);', 1)
    return source
