"""Continuous local-channel knot decoder; formats31–38, committed native clock only."""
def shader(source):
    source=source.replace('digit(31)==30 ||','digit(31)==30 || digit(31)==32 || digit(31)==34 || digit(31)==36 || digit(31)==38 ||')
    source=source.replace('digit(header+31)<=30','digit(header+31)<=38').replace('currentFormat<=30','currentFormat<=38')
    source=source.replace('format==29 || format==30){','format==29 || format==30 || format==33 || format==34 || format==37 || format==38){')
    source=source.replace('nativeExpressionMask=currentFormat>=27 &&','nativeExpressionMask=currentFormat>=27 && currentFormat<=30 &&')
    source=source.replace('int packedModeBits=0;', 'int packedModeBits=0;\nint piecewiseMask=0,piecewiseData=-1;float piecewiseFraction=0.0,piecewiseSpan=1.0;')
    # Knot and step times are fractions of the window, which may span several ticks.
    needle='float t=clamp(age/duration,0.0,1.0);'
    if needle not in source:raise ValueError('Unknown native window clock for piecewise')
    source=source.replace(needle,needle+'piecewiseFraction=t;piecewiseSpan=max(duration,1.0);')
    source=source.replace('int at=indexedPayload+(nativeExpressionMask>=0?6:4),narrow=',
                          'int at=piecewiseData>=0?piecewiseData:indexedPayload+(nativeExpressionMask>=0?6:4),narrow=')
    mode_line=next(line for line in source.splitlines() if 'packedModeBits=currentFormat>=15' in line)
    source=source.replace(mode_line,mode_line+'''
        piecewiseMask=0;piecewiseData=-1;
        if(currentFormat>=31 && currentFormat<=38 && indexedPayload>=0){
            if(currentFormat>=35){
                int descriptor=digit(indexedPayload),header=chosen*mapStride;
                int table=header+38+packedInteger(header+36,2)*2;
                int count=digit(table),highCount=digit(table+1),id=descriptor&63;
                if(highCount==0){
                    int entry=table+2+id*4;
                    packedModeBits=packedInteger(entry,3)|(digit(entry+3)<<21);
                }else{
                    int bits=highCount<=2?1:highCount<=4?2:3,perDigit=7/bits;
                    int highIndex=(digit(table+2+highCount+id/perDigit)>>((id%perDigit)*bits))&((1<<bits)-1);
                    int entry=table+2+highCount+(count+perDigit-1)/perDigit+id*3;
                    packedModeBits=packedInteger(entry,3)|(digit(table+2+highIndex)<<21);
                }
                piecewiseMask=(descriptor&64)!=0?packedInteger(indexedPayload+1,2):0;
                piecewiseData=indexedPayload+1+((descriptor&64)!=0?2:0);
            }else{piecewiseMask=packedInteger(indexedPayload+4,2);piecewiseData=indexedPayload+6;}
        }
''')
    helpers='''
float piecewiseChannel(int channel,vec4 weights){
    if(indexedPayload<0)return channel>=6?1.0:0.0;
    int mask=piecewiseMask;
    if((mask&(1<<channel))==0){
        int savedMask=nativeExpressionMask;nativeExpressionMask=0;
        float value=packedSampleChannel(channel,weights);nativeExpressionMask=savedMask;return value;
    }
    int at=piecewiseData,narrow=(packedModeBits>>27)&1;
    for(int c=0;c<9;c++){int mode=(packedModeBits>>(c*3))&7;at+=packedSampleBytes[mode]-(mode>=5?narrow:0);}
    for(int c=0;c<9;c++){
        if(c>=channel)break;
        if((mask&(1<<c))!=0){int count=digit(at);at+=count==0?digit(at+1)*8-3:count==1?4:count*5-3;}
    }
    int count=digit(at++);
    if(count==0){
        count=digit(at++);float value=float(packedInteger(at,3)-1048576)/16384.0;at+=3;
        for(int k=1;k<127;k++){
            if(k>=count)break;
            uint bits=uint(packedInteger(at,3))|(uint(digit(at+3))<<21)|(uint(digit(at+4))<<28);at+=5;
            float threshold=uintBitsToFloat(bits),next=float(packedInteger(at,3)-1048576)/16384.0;at+=3;
            if(piecewiseFraction<threshold)return value;value=next;
        }
        return value;
    }
    float previousTime=0.0,previous=float(packedInteger(at,3)-1048576)/16384.0;at+=3;
    for(int k=1;k<127;k++){
        if(k>=count)break;
        float nextTime=k==count-1?1.0:float(packedInteger(at,2))/16383.0;
        if(k<count-1)at+=2;
        float next=float(packedInteger(at,3)-1048576)/16384.0;at+=3;
        if(piecewiseFraction<=nextTime)return mix(previous,next,clamp((piecewiseFraction-previousTime)/(nextTime-previousTime),0.0,1.0));
        previous=next;previousTime=nextTime;
    }
    return previous;
}
'''
    source=source.replace('float mapChannel(',helpers+'float mapChannel(',1)
    needle='    int format=digit(header+31);'
    assert needle in source
    source=source.replace(needle,needle+'\n    if(format>=31 && format<=38)return piecewiseChannel(channel,weights);',1)
    return source
