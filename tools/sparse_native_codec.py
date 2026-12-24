"""Lossless experimental map pose codec. Formats 3/4 omit exact identity channels."""
import numpy as np

def convert(window,palette,bone_count,dense=False):
    ids=np.asarray(palette,dtype=np.uint8);inverse={int(v):i for i,v in enumerate(ids)}
    raw=np.asarray(window,dtype=np.uint8);fmt=inverse[int(raw[31])]
    if fmt not in (1,2):raise ValueError('Expected constant-channel compact pose')
    def read(offset,n=2):return sum(inverse[int(raw[offset+i])]<<(7*i) for i in range(n))
    result=np.zeros(1152 if dense else 2048,dtype=np.uint8);result[:32]=raw[:32]
    def write(offset,value,n=2):
        result[offset:offset+n]=ids[[(value>>(7*i))&127 for i in range(n)]]
    cursor=36+bone_count*6
    for bone in range(bone_count):
        directory=36+bone*4;mask=read(directory);source=read(directory+2);start=cursor;defaults=0
        for channel in range(9):
            constant=bool(mask&(1<<channel));count=3 if constant else 12
            default=1048576+(16384 if channel>=6 else 0)
            if constant and read(source,3)==default:defaults|=1<<channel
            else:
                if cursor+count>len(result):raise OverflowError('Sparse window does not fit slot')
                result[cursor:cursor+count]=raw[source:source+count];cursor+=count
            source+=count
        write(36+bone*6,mask);write(38+bone*6,defaults);write(40+bone*6,start)
    root=read(34)
    if root:
        if cursor+48>len(result):raise OverflowError('Sparse root does not fit slot')
        result[cursor:cursor+48]=raw[root:root+48];write(34,cursor);cursor+=48
    else:write(34,0)
    result[31]=ids[4 if dense else 3];write(32,cursor)
    return result,cursor


def shader(source):
    source=source.replace('nativeProgress && digit(31)==2?', 'nativeProgress && (digit(31)==2 || digit(31)==4)?')
    needle='    if(format==1 || format==2){'
    if needle not in source:raise ValueError('Unsupported shader source')
    helper='''
int sparsePop(int bits){
    bits=bits-((bits>>1)&0x5555);
    bits=(bits&0x3333)+((bits>>2)&0x3333);
    bits=(bits+(bits>>4))&0x0f0f;
    return (bits+(bits>>8))&31;
}
'''
    source=source.replace('float mapChannel(',helper+'float mapChannel(')
    source=source.replace(needle,'''    if(format==3 || format==4){
        int directory=header+36+bone*6;
        int defaults=digit(directory+2)|(digit(directory+3)<<7);
        if((defaults&(1<<channel))!=0)return channel>=6?1.0:0.0;
        int mask=digit(directory)|(digit(directory+1)<<7);
        int prior=(1<<channel)-1;
        int start=header+(digit(directory+4)|(digit(directory+5)<<7))
            +channel*12-sparsePop(mask&prior)*9-sparsePop(defaults&prior)*3;
        if((mask&(1<<channel))!=0)return mapValue(start);
        return dot(weights,vec4(mapValue(start),mapValue(start+3),mapValue(start+6),mapValue(start+9)));
    }
'''+needle)
    # Root offset is carried in the compact directory for all compact formats.
    source=source.replace('(digit(header+31)==1 || digit(header+31)==2)', '(digit(header+31)>=1 && digit(header+31)<=4)')
    return source
