"""Formats 7/8 (indexed) and 9/10 (indexed with bounds), legacy/dense slots. Formats 11–14 use point directories and shared payload IDs.

Sorted ranges map bone IDs to shared constant/default masks and fixed21 samples.
Missing ranges mean identity transforms; geometry and pivots remain compiled.
"""


def shader(source):
    if 'int sparsePop(' not in source:
        raise ValueError('Indexed poses require the sparse decoder')
    source = source.replace('digit(31)==2 || digit(31)==4',
                            'digit(31)==2 || digit(31)==8 || digit(31)==10 || digit(31)==12 || digit(31)==14 || digit(31)==4')
    source = source.replace('digit(header+31)<=6', 'digit(header+31)<=14')
    source = source.replace('digit(header+31)<=4', 'digit(header+31)<=14')
    helper = '''
int indexedPayload=-1;
int mapIndexedPayload(int header,int bone){
    int low=0,high=digit(header+36)|(digit(header+37)<<7);
    int count=high;
    if(digit(header+31)>=11){
        for(int step=0;step<14;step++){
            if(low>=high)break;
            int middle=(low+high)/2,at=header+38+middle*3;
            int id=digit(at)|(digit(at+1)<<7);
            if(id<bone)low=middle+1;else high=middle;
        }
        if(low>=count)return -1;
        int at=header+38+low*3;
        if((digit(at)|(digit(at+1)<<7))!=bone)return -1;
        int offset=header+38+count*3+digit(at+2)*2;
        return header+(digit(offset)|(digit(offset+1)<<7));
    }
    // At most 335 six-byte ranges fit a slot; 14 iterations also cover the
    // entire 14-bit directory domain without relying on a compiler unroll.
    for(int step=0;step<14;step++){
        if(low>=high)break;
        int middle=(low+high)/2,at=header+38+middle*6;
        int last=digit(at+2)|(digit(at+3)<<7);
        if(last<bone)low=middle+1;else high=middle;
    }
    if(low>=count)return -1;
    int at=header+38+low*6,first=digit(at)|(digit(at+1)<<7);
    return first>bone?-1:header+(digit(at+4)|(digit(at+5)<<7));
}
'''
    source = source.replace('float mapChannel(', helper+'float mapChannel(', 1)
    needle = '    int format=digit(header+31);'
    if needle not in source:
        raise ValueError('Unknown native channel decoder')
    source = source.replace(needle, needle+'''
    if(format>=7 && format<=14){
        if(indexedPayload<0)return channel>=6?1.0:0.0;
        int mask=digit(indexedPayload)|(digit(indexedPayload+1)<<7);
        int defaults=digit(indexedPayload+2)|(digit(indexedPayload+3)<<7);
        if((defaults&(1<<channel))!=0)return channel>=6?1.0:0.0;
        int prior=(1<<channel)-1;
        int start=indexedPayload+4+channel*12-sparsePop(mask&prior)*9-sparsePop(defaults&prior)*3;
        if((mask&(1<<channel))!=0)return mapValue(start);
        return dot(weights,vec4(mapValue(start),mapValue(start+3),mapValue(start+6),mapValue(start+9)));
    }
''', 1)
    source = source.replace('        if(current<0)break;', '''        if(current<0)break;
        int currentFormat=digit(chosen*mapStride+31);
        indexedPayload=currentFormat>=7 && currentFormat<=14?mapIndexedPayload(chosen*mapStride,current):-1;''')
    source = source.replace('if(format==5 || format==6){', 'if(format==5 || format==6 || format==9 || format==10 || format==13 || format==14){')
    return source
