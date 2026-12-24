"""Pack-compiled MoLang evaluated on received native pose intervals (formats27–30)."""
from gpu_molang import expression

def catalog(animation):
    result=set()
    def visit(value):
        if isinstance(value,dict):
            for child in value.values():visit(child)
        elif isinstance(value,list):
            for child in value:visit(child)
        elif isinstance(value,str) and any(q in value.lower() for q in ('q.anim_time','query.anim_time','q.time','query.time','q.life_time','query.life_time')):
            source=value.strip().lower()
            try:expression(source,[])
            except ValueError:return
            result.add(source)
    visit({name:clip for name,clip in animation.get("animations",{}).items() if clip.get("animation_length",0)==0})
    if len(result)>16384:raise ValueError('Native expression catalog exceeds14-bit IDs')
    return sorted(result)

def shader(source,expressions):
    source=source.replace('digit(31)==26 ||','digit(31)==26 || digit(31)==28 || digit(31)==30 ||')
    source=source.replace('digit(header+31)<=26','digit(header+31)<=30').replace('currentFormat<=26','currentFormat<=30')
    source=source.replace('format>=15 && format<=26','format>=15 && format<=30')
    source=source.replace('format==25 || format==26){','format==25 || format==26 || format==29 || format==30){')
    source=source.replace('int packedModeBits=0;','int packedModeBits=0;\nint nativeExpressionMask=0;float nativeExpressionOffset=0.0;')
    begin=source.index('float packedChannel(')
    end=source.index('\nfloat mapChannel(',begin)
    samples=source[begin:end].replace('float packedChannel(','float packedSampleChannel(',1)
    samples=samples.replace('int at=indexedPayload+4,narrow=', 'int at=indexedPayload+(nativeExpressionMask>=0?6:4),narrow=')
    function='float nativeExpression(int id,float animTime){\n'
    for i,expr in enumerate(expressions):function+=f'if(id=={i})return {expression(expr,[])};\n'
    function+='return 0.0;}\n'
    wrapper='''float packedChannel(int channel,vec4 weights){
    if(nativeExpressionMask>=0 && (nativeExpressionMask&(1<<channel))!=0){
        int at=indexedPayload+6,narrow=(packedModeBits>>27)&1;
        for(int c=0;c<9;c++){int prior=(packedModeBits>>(c*3))&7;at+=packedSampleBytes[prior]-(prior>=5?narrow:0);}
        for(int c=0;c<9;c++){if(c>=channel)break;if((nativeExpressionMask&(1<<c))!=0)at+=12;}
        int id=packedInteger(at,2);
        float bias=float(packedInteger(at+2,3)-1048576)/16384.0;
        float gain=float(packedInteger(at+5,3)-1048576)/16384.0;
        float phase=float(packedInteger(at+8,3)-32768),rate=float(digit(at+11)-1);
        return bias+gain*nativeExpression(id,(phase+rate*nativeExpressionOffset)/20.0);
    }
    return packedSampleChannel(channel,weights);
}
'''
    # Piecewise sampling must not pull the entire expression catalog into another
    # inlined decoder call graph; it calls this expression-free leaf directly.
    source=source[:begin]+samples+'\n'+function+wrapper+source[end:]
    needle='float t=clamp(age/duration,0.0,1.0);'
    assert needle in source
    source=source.replace(needle,needle+'nativeExpressionOffset=t*duration;')
    needle='packedModeBits=currentFormat>=15 && indexedPayload>=0?'
    assert needle in source
    source=source.replace(needle,'nativeExpressionMask=currentFormat>=27 && indexedPayload>=0?(digit(indexedPayload+4)|(digit(indexedPayload+5)<<7)):-1;\n        '+needle)
    return source
