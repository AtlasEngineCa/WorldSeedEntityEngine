"""Root track and look-ahead clock for bundled GPU packs.

Without this, every pose window carries the model's root (position, rotation, scale) for one
server tick, so a moving model needs a whole new window each tick. With it:

* the root is read from a small ring of per-tick keyframes at the end of the history area, so
  a window holds bone motion only and may be published several ticks before it is played;
* the clock may trail the newest window by up to sixteen ticks, because windows now extend
  into the future, and its low-FPS floor is measured from the newest commit;
* a window may be prefetched: published together with up to three before it, so a crowd's
  maps change once per four curves. Header digit 27 holds how many ticks after its commit it starts
  (slot zero's digit 27 belongs to the map, and the server never puts a prefetched window
  there). Among started windows the one committed last wins, so a prefetched curve that a
  later commit replaced is never played; then the latest start, then the newest generation.

Key layout (ROOT_KEYS keys of ROOT_KEY_STRIDE map pixels, key index = sequence mod ROOT_KEYS):
  0      sequence & 127 (rejects a stale key)
  1      translation exponent + 1 (0 = never written)
  2..10  translation xyz, fixed21
  11..22 rotation quaternion, fixed21
  23..25 scale ratio, fixed21
"""
import re

ROOT_KEYS = 46  # NativePoseStream.ROOT_KEYS (leaves 84 B inside 1280 B for analytic root + bone loop)
ROOT_KEY_STRIDE = 26
ANALYTIC_ROOT_OFFSET = ROOT_KEYS * ROOT_KEY_STRIDE  # 1196
ROOT_TRACK_BYTES = 1280  # 10 whole map rows (46*26 = 1196 + 65 B analytic root + 12 B bone loop = 1273 <= 1280)

FUNCTIONS = '''
vec3 rootTrackTranslation=vec3(0.0);vec4 rootTrackRotation=vec4(0.0,0.0,0.0,1.0);float rootTrackScale=1.0;
vec4 mapMulQuaternion(vec4 a,vec4 b){
    return vec4(a.w*b.x+a.x*b.w+a.y*b.z-a.z*b.y,a.w*b.y-a.x*b.z+a.y*b.w+a.z*b.x,
                a.w*b.z+a.x*b.y-a.y*b.x+a.z*b.w,a.w*b.w-a.x*b.x-a.y*b.y-a.z*b.z);
}
bool mapAnalyticRoot(int whole,float partial){
    int at=bundleRootTrack+%d;
    if(digit(at)!=1)return false;
    int t0=digit(at+1)|(digit(at+2)<<7)|(digit(at+3)<<14);
    if(whole<t0)return false;
    int exponent=digit(at+4);
    if(exponent<1)return false;
    float posScale=exp2(float(exponent-1));
    float t=float(whole-t0)+partial;
    vec4 q0=vec4(mapValue(at+5),mapValue(at+8),mapValue(at+11),mapValue(at+14));
    vec3 omega=vec3(mapValue(at+17),mapValue(at+20),mapValue(at+23))*(1.0/64.0);
    float ratio=mapValue(at+26);
    vec3 c=vec3(mapValue(at+29),mapValue(at+32),mapValue(at+35))*posScale;
    vec3 A=vec3(mapValue(at+38),mapValue(at+41),mapValue(at+44))*posScale;
    vec3 B=vec3(mapValue(at+47),mapValue(at+50),mapValue(at+53))*posScale;
    vec3 w=vec3(mapValue(at+56),mapValue(at+59),mapValue(at+62))*(1.0/64.0);
    vec3 pos;
    pos.x=w.x>0.0?(c.x+A.x*cos(w.x*t)+B.x*sin(w.x*t)):(c.x+(A.x+B.x*t)*t*(1.0/64.0));
    pos.y=w.y>0.0?(c.y+A.y*cos(w.y*t)+B.y*sin(w.y*t)):(c.y+(A.y+B.y*t)*t*(1.0/64.0));
    pos.z=w.z>0.0?(c.z+A.z*cos(w.z*t)+B.z*sin(w.z*t)):(c.z+(A.z+B.z*t)*t*(1.0/64.0));
    float wLen=length(omega);
    vec4 rot=q0;
    if(wLen>1e-7){
        float halfAng=0.5*wLen*t;
        vec4 dq=vec4(omega*(sin(halfAng)/wLen),cos(halfAng));
        rot=mapMulQuaternion(dq,q0);
    }
    rootTrackTranslation=pos;rootTrackRotation=rot;rootTrackScale=ratio;
    return true;
}
bool mapRootKey(int sequence,out vec3 translation,out vec4 rotation,out float ratio){
    int at=bundleRootTrack+(sequence-%d*int(floor(float(sequence)/%d.0)))*%d,exponent=digit(at+1);
    if(exponent<1 || digit(at)!=(sequence&127))return false;
    translation=vec3(mapValue(at+2),mapValue(at+5),mapValue(at+8))*exp2(float(exponent-1));
    rotation=vec4(mapValue(at+11),mapValue(at+14),mapValue(at+17),mapValue(at+20));ratio=mapValue(at+23);
    return true;
}
// The root at an absolute clock: active analytic trajectory if >= t0, else discrete keys.
bool mapRootAt(int whole,float partial){
    if(mapAnalyticRoot(whole,partial))return true;
    vec3 ta,tb;vec4 qa,qb;float ra,rb;
    bool a=mapRootKey(whole,ta,qa,ra),b=mapRootKey(whole+1,tb,qb,rb);
    if(!a && !b){if(!mapRootKey(whole-1,ta,qa,ra))return false;a=true;}
    if(!a){ta=tb;qa=qb;ra=rb;}
    if(!b){tb=ta;qb=qa;rb=ra;}
    rootTrackTranslation=mix(ta,tb,partial);rootTrackRotation=mapSlerp(qa,qb,partial);rootTrackScale=mix(ra,rb,partial);
    return true;
}
''' % (ANALYTIC_ROOT_OFFSET, ROOT_KEYS, ROOT_KEYS, ROOT_KEY_STRIDE)


def _replace(source, old, new):
    if source.count(old) != 1:
        raise ValueError('Unknown native shader layout for look-ahead: ' + old[:60])
    return source.replace(old, new)


PREFETCH_DELAY_DIGIT = 27  # NativePoseStream.PREFETCH_DELAY_DIGIT
DELAY = f'(slot==0?0:clamp(digit(header+{PREFETCH_DELAY_DIGIT}),0,127))'


def shader(source):
    """Patch a merged bundle vertex shader (entity or outline)."""
    # The newest commit and the end of the newest committed (not prefetched) window.
    source = _replace(source, '    int clockBase=0,latestStart=0,latestEnd=0;',
                      '    int clockBase=0,latestStart=0,latestEnd=0,latestCommit=0,committedEnd=0;')
    source = _replace(source, '            latestStart=max(latestStart,start);latestEnd=max(latestEnd,start+span);',
                      '            latestStart=max(latestStart,start);latestEnd=max(latestEnd,start+span);\n'
                      f'            {{int delay={DELAY};latestCommit=max(latestCommit,start-delay);'
                      'if(delay==0)committedEnd=max(committedEnd,start+span);}')
    source = _replace(source, 'latestLocal=float(latestStart-clockBase),endLocal=float(latestEnd-clockBase);',
                      'latestLocal=float(latestStart-clockBase),endLocal=float(latestEnd-clockBase),'
                      'commitLocal=float(latestCommit-clockBase),committedEndLocal=float(committedEnd-clockBase);')
    source, count = re.subn(r'if\(radius<([0-9.]+) \|\| radius>4096\.02\)clock=endLocal;',
                            r'if(radius<\1 || radius>4096.02)clock=committedEndLocal;', source)
    if count != 1:
        raise ValueError('Unknown orbit chord guard for look-ahead')
    # Selection: the window committed last, then the latest start, then the newest generation.
    source = _replace(source, '    int chosen=-1;float age=1e20;float duration=2.0;int generation=-1;',
                      '    int chosen=-1;float age=1e20;float duration=2.0;int generation=-1;int chosenCommit=-2147483647;')
    source = _replace(source, '        chosen=-1;age=1e20;generation=-1;\n',
                      '        chosen=-1;age=1e20;generation=-1;chosenCommit=-2147483647;\n')
    # The committed floor's reselection first: the main selector's line is a suffix of it.
    select = '            if(delta<age || (delta==age && nextGeneration>generation)){age=delta;chosen=slot;duration=float(span);generation=nextGeneration;}'
    if source.count(select) != 1:
        raise ValueError('Unknown committed floor selector for look-ahead')
    source = source.replace(select,
                            f'            {{int commit=start-{DELAY};\n'
                            '            if(commit>chosenCommit || commit==chosenCommit && (delta<age || (delta==age && nextGeneration>generation)))'
                            '{age=delta;chosen=slot;duration=float(span);generation=nextGeneration;chosenCommit=commit;}}')
    select = '        if(delta<age || (delta==age && nextGeneration>generation)){age=delta;chosen=slot;duration=float(span);generation=nextGeneration;}'
    if source.count(select) != 1:
        raise ValueError('Unknown native window selector for look-ahead')
    source = source.replace(select,
                            f'        {{int commit=start-{DELAY};\n'
                            '        if(commit>chosenCommit || commit==chosenCommit && (delta<age || (delta==age && nextGeneration>generation)))'
                            '{age=delta;chosen=slot;duration=float(span);generation=nextGeneration;chosenCommit=commit;}}')
    source = _replace(source, 'bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){\n    uv=UV0;mapRuntime=0;',
                      FUNCTIONS + 'bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){\n    uv=UV0;mapRuntime=0;')
    # Windows reach into the future now, so the clock legitimately trails the newest end; it may
    # not trail the newest commit by much, and never runs past the newest end.
    source = _replace(source, 'if(clock<endLocal-8.0 || clock>endLocal+.5)clock=endLocal;',
                      'if(clock<commitLocal-16.0)clock=committedEndLocal;else if(clock>endLocal+.5)clock=endLocal;')
    # Bound replay age from the newest commit: no window's end is "now" any more.
    source, count = re.subn(r'newestCommittedEnd-(\d+\.\d+)', r'(float(latestCommit-clockBase)-\1)', source)
    if count != 2:
        raise ValueError('Unknown committed floor for look-ahead')
    # Read the root once the clock is final, before culling and skinning use it.
    source = _replace(source, '    if(chosen<0)return false;\n    if(nativeProgress){\n        int header=chosen*mapStride,format=digit(header+31);',
                      '    if(chosen<0)return false;\n    if(!mapRootAt(clockBase+int(floor(clock)),fract(clock)))return false;\n'
                      '    if(nativeProgress){\n        int header=chosen*mapStride,format=digit(header+31);')
    source = _replace(source, 'if(radius>0.0 && !mapBoundVisible(position,radius))return false;',
                      'if(radius>0.0 && !mapBoundVisible(position+rootTrackTranslation,radius*abs(rootTrackScale)))return false;')
    start = source.index('    if(nativeProgress && digit(chosen*mapStride+29)>=1){')
    end = source.index('    position+=p;return true;', start)
    source = (source[:start]
              + '    p=mapRotateQuaternion(rootTrackRotation,p*rootTrackScale)+rootTrackTranslation;\n'
                '    normal=mapRotateQuaternion(rootTrackRotation,normal)*sign(rootTrackScale);\n'
              + source[end:])
    # The carrier is drawn without face culling, so a zero-thickness plane (a wing membrane)
    # would draw both of its sides at the same depth and the two textures would fight. Positions
    # are relative to the camera here: drop every face whose normal points away from it. The
    # glow outline is one flat colour and keeps both sides.
    # A face whose texture region has no width or no height (the edge of a flat plane) has
    # nothing to show; drawn, it samples a stray row of texels and appears as a dashed line.
    lookup = 'vec3 floatUv=mapVertexUV(vertex);int face=int(floatUv.z);'
    if lookup in source:
        source = _replace(source, lookup, lookup + '\n'
                          '#ifndef WSEE_OUTLINE_PASS\n'
                          '    {vec3 across=mapVertexUV(vertex-(vertex%4)+((vertex%4)+2)%4);'
                          'if(across.x==floatUv.x || across.y==floatUv.y)return false;}\n'
                          '#endif\n')
    return _replace(source, '    position+=p;return true;',
                    '    position+=p;\n'
                    '#ifndef WSEE_OUTLINE_PASS\n'
                    '    if(dot(normal,position)>0.0)return false;\n'
                    '#endif\n'
                    '    return true;')
