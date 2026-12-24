"""Optional bounded age for vanilla's render-driven native interpolation clock."""
def shader(source,lag_ticks=2):
    if lag_ticks<1:raise ValueError('Committed lag bound must retain at least one interpolation tick')
    needle='    int chosen=-1;float age=1e20;float duration=2.0;int generation=-1;'
    if needle not in source:raise ValueError('Unknown native window selector')
    source=source.replace(needle,needle+'\n    float newestCommittedEnd=0.0;')
    needle='        float delta=nativeProgress?clock-float(start):float(elapsed)+partialTick;'
    source=source.replace(needle,needle+'\n        if(nativeProgress)newestCommittedEnd=max(newestCommittedEnd,float(start+span));')
    needle='    if(chosen<0 && nativeProgress && retained>=0){chosen=retained;age=0.0;duration=retainedDuration;}'
    if needle not in source:raise ValueError('Unknown retained-history selector')
    source=source.replace(needle,f'''
    // Map windows contain committed motion only. A low-FPS vanilla lastProgress
    // must not keep replaying an arbitrarily old portion of received history.
    // This never extrapolates: the normal endpoint clamp still holds on stalls.
    if(nativeProgress && clock<newestCommittedEnd-{float(lag_ticks)}){{
        clock=max(0.0,newestCommittedEnd-{float(lag_ticks)});
        chosen=-1;age=1e20;generation=-1;
        for(int slot=0;slot<14;slot++){{
            if(slot>=(mapStride==1152?14:8))break;
            int header=slot*mapStride,span=digit(header+7);if(span<1||span>8)continue;
            int start=digit(header+9)|(digit(header+10)<<7)|(digit(header+11)<<14);
            float delta=clock-float(start);if(delta<0.0)continue;
            int nextGeneration=digit(header+20)|(digit(header+21)<<7)|(digit(header+22)<<14);
            if(delta<age || (delta==age && nextGeneration>generation)){{age=delta;chosen=slot;duration=float(span);generation=nextGeneration;}}
        }}
    }}
'''+needle)
    return source
