"""Negotiated bounded display clock. Modes2..6: linear/orbit/fractional-step band/integer-step/both step flags."""
import math

# The display glides from target to target (GpuCarrierDisplay.GLIDE), so it travels inside the circle.
# A chord of this many ticks still decodes to within a sixth of a tick; it leaves room for late targets
# and for a display that was not drawn for a while.
CHORD_TICKS=64
CHORD_MIN=round(4096.0*math.cos(math.pi*CHORD_TICKS/1024.0),1)

def shader(source):
    inner=CHORD_MIN
    source=source.replace('bool nativeProgress=digit(8)==2;', 'bool nativeProgress=digit(8)>=2 && digit(8)<=6;bool orbitClock=digit(8)>=3 && digit(8)<=6;')
    source=source.replace('int mapStride=2048;','int mapStride=2048;bool nativeStepBand=false;')
    needle='    float clock=GameTime*24000.0;'
    if needle not in source:raise ValueError('Unknown clock declaration')
    source=source.replace(needle,needle+'''
    int clockBase=0,latestStart=0,latestEnd=0;
    if(orbitClock){
        for(int slot=0;slot<14;slot++){
            if(slot>=(mapStride==1152?14:8))break;
            int header=slot*mapStride,span=digit(header+7);if(span<1 || span>8)continue;
            int start=digit(header+9)|(digit(header+10)<<7)|(digit(header+11)<<14);
            latestStart=max(latestStart,start);latestEnd=max(latestEnd,start+span);
        }
        clockBase=(latestStart/1024)*1024;
    }''')
    needle='        clock=max(0.0,(position.x-originX)/16.0);\n        position.x=originX;'
    if needle not in source:raise ValueError('Unknown native linear clock')
    source=source.replace(needle,'''
        if(orbitClock){
            int root=(digit(34)|(digit(35)<<7))+48;
            int block=(digit(root)|(digit(root+1)<<7)|(digit(root+2)<<14)|(digit(root+3)<<21))-33554432;
            float fraction=float(digit(root+4)|(digit(root+5)<<7)|(digit(root+6)<<14))/1048576.0;
            float originZ=float(block-CameraBlockPos.z)+fraction+CameraOffset.z;
            vec2 orbit=vec2(position.x-originX,position.z-originZ);
            float radius=length(orbit),latestLocal=float(latestStart-clockBase),endLocal=float(latestEnd-clockBase);
            // A long coalesced chord has no reliable phase. Hold a committed
            // endpoint until vanilla reaches a short, well-conditioned chord.
            if(radius<'''+repr(inner)+''' || radius>4096.02)clock=endLocal;
            else {
                // atan's global-angle error is largest near diagonal quadrants.
                // Reachable history is only a few ticks from the latest target,
                // so decode its small relative angle instead of a full revolution.
                float theta=float(latestStart%1024)*(6.283185307179586/1024.0);
                vec2 axis=vec2(cos(theta),sin(theta));
                clock=latestLocal+atan(orbit.y*axis.x-orbit.x*axis.y,dot(orbit,axis))*(1024.0/6.283185307179586);
                if(clock<endLocal-8.0 || clock>endLocal+.5)clock=endLocal;
            }
            position.z=originZ;
        } else clock=max(0.0,(position.x-originX)/16.0);
        position.x=originX;''')
    needle='        int elapsed=wholeTick-start;'
    if needle not in source:raise ValueError('Unknown native selector')
    source=source.replace(needle,'        if(orbitClock)start-=clockBase;\n'+needle)
    needle='            int start=digit(header+9)|(digit(header+10)<<7)|(digit(header+11)<<14);\n            float delta=clock-float(start);'
    if needle not in source:raise ValueError('Orbit clock requires committed floor')
    source=source.replace(needle,'            int start=(digit(header+9)|(digit(header+10)<<7)|(digit(header+11)<<14))-clockBase;\n            float delta=clock-float(start);')
    # Integer-step targets use duration-zero native metadata: fractional clocks
    # immediately before that target are not reachable interpolation states.
    # atan can nevertheless decode the exact endpoint slightly below its integer.
    # Correct only that tagged endpoint, on the early side and within PHASE_ERROR;
    # ordinary curves and their clock phase remain untouched.
    needle='float delta=nativeProgress?clock-float(start):float(elapsed)+partialTick;'
    if needle not in source:raise ValueError('Unknown native selector delta')
    source=source.replace(needle,needle+'\n        if(orbitClock && delta<0.0 && delta>=-0.000244140625 && digit(header+8)>=5)delta=0.0;')
    source=source.replace('float t=clamp(age/duration,0.0,1.0);','nativeStepBand=(digit(chosen*mapStride+8)==4 || digit(chosen*mapStride+8)==6);float t=clamp(age/duration,0.0,1.0);')
    # The band is 1/2048 of a tick; step thresholds are fractions of the window's span.
    needle='if(piecewiseFraction<threshold)return value;value=next;'
    if needle in source:source=source.replace(needle,'if(piecewiseFraction<threshold-(nativeStepBand?0.00048828125/piecewiseSpan:0.0))return value;if(nativeStepBand && piecewiseFraction<threshold+0.00048828125/piecewiseSpan)return (value+next)*0.5;value=next;')
    return source
