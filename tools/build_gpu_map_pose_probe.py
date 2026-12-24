#!/usr/bin/env python3
"""Build an isolated vanilla runtime-map pose renderer fixture, never the production pack."""
import base64
import argparse
import json
import math
import zipfile
import shutil
from types import SimpleNamespace
from pathlib import Path

import numpy as np
from animation_quality import Rig
from animation_pack_local import hierarchy, local_samples
from map_carrier import tagged_carriers
from native_map_layout import NativeMapLayout
from map_palette_decoder import shader_palette_decoder
from vanilla_shaders import core_source, finalize, pack_mcmeta

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--dense-history',action='store_true',help='Opt into fourteen compact native history slots')
parser.add_argument('--sparse-native',action='store_true',help='Omit exactly default native pose channels without losing precision')
parser.add_argument('--bounded-native',action='store_true',help='Encode conservative native sphere bounds for offscreen work rejection')
parser.add_argument('--model-contract',type=Path,help='Generic compiled geometry contract from export_runtime_model.py')
parser.add_argument('--asset-root',type=Path,help='Compiled resource root for a generic contract')
parser.add_argument('--out',type=Path,help='Isolated output directory for a generic runtime pack')
parser.add_argument('--packed-native-samples',action='store_true',help='Losslessly encode exact sample endpoints and small residuals; requires indexed poses')
parser.add_argument('--shared-native-channels',action='store_true',help='Share exact scalar samples across bone channels; opt-in negotiated format')
parser.add_argument('--piecewise-native',action='store_true',help='Validate and encode adaptive local knots for sharp continuous curves')
parser.add_argument('--native-expressions',action='store_true',help='Compile deterministic MoLang sources into the committed native shader')
parser.add_argument('--indexed-native',action='store_true',help='Omit identity bones and share identical bone motion; required automatically above 64 bones')
parser.add_argument('--orbit-clock',action='store_true',help='Use a bounded native display clock; requires indexed poses and committed floor')
parser.add_argument('--committed-floor',action='store_true',help='Bound native interpolation to received committed history (playback lag plus one tick)')
parser.add_argument('--playback-lag',type=int,default=1,help='Ticks the client plays behind the newest committed pose (1..4); larger values absorb network jitter')
parser.add_argument('--channels',type=int,default=256,help='Reserved simultaneous native models (1..1024, default 256)')
args=parser.parse_args()
if not 1<=args.channels<=1024:parser.error('--channels must be between 1 and 1024')
if args.orbit_clock and not(args.indexed_native and args.committed_floor):parser.error('--orbit-clock requires --indexed-native and --committed-floor')
if not 1<=args.playback_lag<=4 or (args.playback_lag>1 and not args.orbit_clock):parser.error('--playback-lag is 1..4 and needs --orbit-clock above 1')
if args.shared_native_channels:args.piecewise_native=True
if args.piecewise_native:args.native_expressions=True
if args.native_expressions:args.packed_native_samples=True
if args.packed_native_samples:args.indexed_native=True
if args.model_contract and (args.asset_root is None or args.out is None):parser.error('generic export requires --asset-root and --out')
if not args.model_contract and (args.asset_root or args.out):parser.error('--asset-root/--out require --model-contract')
if args.indexed_native and not args.sparse_native:parser.error('--indexed-native requires --sparse-native')
if args.bounded_native and not args.sparse_native:parser.error('--bounded-native requires --sparse-native')

ROOT=Path(__file__).resolve().parent.parent
BASE=ROOT/'build/performance'; CANONICAL=BASE/'map-texture-probe'
OUT=args.out.resolve() if args.model_contract else CANONICAL; PACK=OUT/'pack'
OUT.mkdir(parents=True,exist_ok=True)
# The 128 map colors that carry base-128 digits; Java (NativePoseEncoder) uses the same ids.
palette=json.loads((ROOT/'tools/protocol/map_palette.json').read_text()); ids=np.array(palette['ids'],dtype=np.uint8)
decoder=shader_palette_decoder(palette['rgba']).replace('mapTexture','Sampler0')+'''vec3 rotateEuler(vec3 a,vec3 v){
    vec3 c=cos(a*.5),s=sin(a*.5);
    vec4 q=vec4(s.x*c.y*c.z-c.x*s.y*s.z,c.x*s.y*c.z+s.x*c.y*s.z,c.x*c.y*s.z-s.x*s.y*c.z,c.x*c.y*c.z+s.x*s.y*s.z);
    return v+2.0*cross(q.xyz,cross(q.xyz,v)+q.w*v);
}
'''


def write(path,text):
    path.parent.mkdir(parents=True,exist_ok=True);path.write_text(text)


def vectors(name,values,kind='vec4'):
    return f'const {kind} {name}[]= {kind}[]('+','.join(kind+'('+','.join(f'{float(v):.10f}' for v in row)+')' for row in values)+');\n'


def encode(values):
    fixed=np.rint(np.asarray(values).ravel()*16384).astype(np.int64)+1048576
    if np.any((fixed<0)|(fixed>=2097152)):raise ValueError('fixed21 range')
    return ids[((fixed[:,None]>>np.array([0,7,14]))&127).ravel()]


def uint_vectors(name, values):
    kind=f'uvec{len(values[0])}'
    return f'const {kind} {name}[]={kind}[]('+','.join(kind+'('+','.join(str(int(v))+'u' for v in row)+')' for row in values)+');\n'


hierarchy_depth=32;appearance_offset=16128;native_slots=8;dense_slots=14
contract=None;native_expressions=[];uv_bits_u=9;uv_bits_v=9;uv_precision=1;texture_width=texture_height=512
if args.model_contract:
    from PIL import Image
    from static_texture_shader import generate
    contract=json.loads(args.model_contract.read_text());bones=contract['bones']
    if not 1<=len(bones)<=16384:raise ValueError('Native bone IDs require 1..16384 bones')
    if len(bones)>64:args.indexed_native=True;args.dense_history=True
    if args.indexed_native and not args.sparse_native:raise ValueError('Indexed rigs require --sparse-native')
    hierarchy_depth=1
    layout = NativeMapLayout.for_bones(len(bones))
    appearance_offset = layout.shader_appearance_offset
    native_slots = layout.appearance_offset // 2048
    dense_slots = layout.appearance_offset // 1152
    if len(bones)>18 and not args.sparse_native:raise ValueError('Extended rig requires --sparse-native')
    names=[b['name'] for b in bones]
    if len(set(names))!=len(names):raise ValueError('Duplicate bone name')
    parents=[names.index(b['parent']) if b.get('parent') else -1 for b in bones]
    depths={}
    for bone in range(len(bones)):
        seen=set();chain=[];current=bone
        while current>=0 and current not in depths:
            if current in seen:raise ValueError('Parent cycle')
            seen.add(current);chain.append(current);current=parents[current]
        depth=depths.get(current,0)
        for current in reversed(chain):
            depth+=1;depths[current]=depth;hierarchy_depth=max(hierarchy_depth,depth)
    rig=SimpleNamespace(names=names,scale=float(contract['scale']))
    if args.native_expressions:
        from native_expression_shader import catalog
        native_expressions=catalog(json.loads((args.asset_root/'models'/contract['model_id']/'model.animation.json').read_text()))
    pivots=np.array([b['pivot'] for b in bones])/4;offsets=np.array([b['offset'] for b in bones])/4
    descriptors=contract['descriptors'];metadata=dict(boneNames=names,descriptors=descriptors)
    # One padded atlas supports different source texture sizes without another sampler.
    textures=contract['textures'];used_textures={d['texture'] for d in descriptors}
    images={key:Image.open(args.asset_root/value['path']).convert('RGBA') for key,value in textures.items() if key in used_textures}
    texture_width=max(im.width+2 for im in images.values());texture_height=sum(im.height+2 for im in images.values())
    atlas=Image.new('RGBA',(texture_width,texture_height));origins={};top=0
    for key,im in images.items():
        padded=np.pad(np.asarray(im),((1,1),(1,1),(0,0)),mode='edge')
        atlas.paste(Image.fromarray(padded),(0,top));origins[key]=(1,top+1);top+=im.height+2
    atlas.save(OUT/'runtime_texture.png')
    for d in descriptors:d['visualPixelUV']=[float(v)+origins[d['texture']][i] for i,v in enumerate(d['visualPixelUV'])]
    static_colors,texture_stats=generate(OUT/'runtime_texture.png')
    # CPU fallback keeps its original compiled model and texture resources.
    shutil.copytree(args.asset_root/'resourcepack',PACK,dirs_exist_ok=True)
    write(OUT/'model_contract.json',json.dumps(contract,separators=(',',':')))
else:
    rig=Rig(BASE,BASE/'gpu-pack/cont_smash-rig-input.json')
    parents,pivots,offsets=hierarchy(rig)
    metadata=json.loads((BASE/'gpu-pack/cont_smash-metadata.json').read_text())
    descriptors=metadata['descriptors']
    assert metadata['boneNames']==rig.names
    static_colors=(OUT/'static_color_vector.glsl').read_text()
n=len(descriptors); copies=math.ceil(n/216); padded=copies*216
carrier=tagged_carriers(copies)
faces={'down':[(0,0,1),(0,0,0),(1,0,0),(1,0,1)],'up':[(0,1,0),(0,1,1),(1,1,1),(1,1,0)],
       'north':[(1,1,0),(1,0,0),(0,0,0),(0,1,0)],'south':[(0,1,1),(0,0,1),(1,0,1),(1,1,1)],
       'west':[(0,1,0),(0,0,0),(0,0,1),(0,1,1)],'east':[(1,1,1),(1,0,1),(1,0,0),(1,1,0)]}
cube_data=[];uv_data=[];maximum_mesh_error=0.
assert n%24==0
for start in range(0,n,24):
    group=descriptors[start:start+24];corners={}
    assert len({d['face'] for d in group})==6 and len({d['boneIndex'] for d in group})==1
    for d in group:corners[faces[d['face']][d['vertex']]]=np.array(d['localVertex'])
    origin=corners[(0,0,0)];edges=np.array([corners[c]-origin for c in [(1,0,0),(0,1,0),(0,0,1)]])
    cube_data.extend([list(origin)+[group[0]['boneIndex']],*[list(edge)+[0] for edge in edges]])
    for d in group:
        actual=origin+np.array(faces[d['face']][d['vertex']])@edges
        maximum_mesh_error=max(maximum_mesh_error,float(np.linalg.norm(actual-d['localVertex'])))
    for f in range(6):
        ds=group[f*4:f*4+4];face=list(faces).index(ds[0]['face']);words=[]
        for d in ds:
            if contract:continue
            u,v=np.rint(np.array(d['visualPixelUV'])*uv_precision).astype(int)
            assert 0<=u<(1<<uv_bits_u) and 0<=v<(1<<uv_bits_v)
            words.append(int(u)|(int(v)<<uv_bits_u)|(face<<(uv_bits_u+uv_bits_v)))
        if not contract:uv_data.append(words)
assert maximum_mesh_error<1e-6,maximum_mesh_error
mesh=vectors('mapCubes',cube_data)
if contract:
    from static_vertex_uv import vertex_uv_shader
    uv_shader,uv_storage=vertex_uv_shader([
        tuple(d['visualPixelUV'])+(list(faces).index(d['face']),) for d in descriptors])
    mesh+=uv_shader
else:mesh+=uint_vectors('mapUV',uv_data)
mesh+='const ivec4 mapCorners[]=ivec4[]('+','.join('ivec4('+','.join(str(x+2*y+4*z) for x,y,z in corners)+')' for corners in faces.values())+');\n'
constants='const int mapParents[]=int[]('+','.join(map(str,parents))+');\n'
constants+=vectors('mapPivots',pivots,'vec3')+vectors('mapOffsets',offsets,'vec3')
marker='all(equal(textureSize(Sampler0,0),ivec2(128))) && all(equal(ivec3(round(texelFetch(Sampler0,ivec2(0,0),0).rgb*255.0)),ivec3(127,178,56))) && all(equal(ivec3(round(texelFetch(Sampler0,ivec2(1,0),0).rgb*255.0)),ivec3(255,0,0)))'
guard='#if defined(PER_FACE_LIGHTING) && defined(ALPHA_CUTOUT) && !defined(NO_OVERLAY) && !defined(EMISSIVE) && !defined(DISSOLVE) && !defined(APPLY_TEXTURE_MATRIX)\n'
functions='flat out int mapRuntime;\nflat out int mapHit;\nint mapVertexIndex=-1;\n'+guard+decoder+constants+mesh+carrier['shader']+f'''
float mapValue(int offset){{int b=digit(offset)|(digit(offset+1)<<7)|(digit(offset+2)<<14);return float(b-1048576)/16384.0;}}
vec3 mapRotateQuaternion(vec4 q,vec3 p){{return p+2.0*cross(q.xyz,cross(q.xyz,p)+q.w*p);}}
vec4 mapSlerp(vec4 a,vec4 b,float t){{
    a=normalize(a);b=normalize(b);float d=dot(a,b);
    if(d<0.0){{b=-b;d=-d;}}
    if(d>0.9995)return normalize(mix(a,b,t));
    float angle=acos(clamp(d,-1.0,1.0));
    return (sin((1.0-t)*angle)*a+sin(t*angle)*b)/sin(angle);
}}
int mapStride=2048;
float mapChannel(int slot,int bone,int channel,vec4 weights){{
    int header=slot*mapStride;
    int format=digit(header+31);
    if(format==1 || format==2){{
        int directory=header+36+bone*4;
        int mask=digit(directory)|(digit(directory+1)<<7);
        int start=digit(directory+2)|(digit(directory+3)<<7);
        // Population count of the preceding at-most-eight mask bits (GLSL330).
        int bits=mask&((1<<channel)-1);
        bits=bits-((bits>>1)&0x5555);
        bits=(bits&0x3333)+((bits>>2)&0x3333);
        bits=(bits+(bits>>4))&0x0f0f;
        bits=(bits+(bits>>8))&31;
        start+=header+channel*12-bits*9;
        if((mask&(1<<channel))!=0)return mapValue(start);
        return dot(weights,vec4(mapValue(start),mapValue(start+3),mapValue(start+6),mapValue(start+9)));
    }}
    int start=header+32+(bone*9+channel)*3;
    int stride={len(rig.names)*27};
    return dot(weights,vec4(mapValue(start),mapValue(start+stride),mapValue(start+stride*2),mapValue(start+stride*3)));
}}
bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){{
    uv=UV0;mapRuntime=0;mapHit=0;
    if(!({marker}))return true;
    mapRuntime=1;mapVertexIndex=carrierVertex();if(mapVertexIndex<0)return false;
    // Copy identity is encoded in the native normal orientation. The complete
    // vertex address is independent of shared-buffer offsets and draw ordering.
    int vertex=mapVertexIndex;
    if(vertex>={n})return false;
    // Native mode uses vanilla's bounded display transformation interpolation.
    // Its target advances only when a committed server pose is published. No
    // clock wrap, time packet or absent heartbeat can reopen a completed window.
    bool nativeProgress=digit(8)==2;
    mapStride=nativeProgress && digit(31)==2?1152:2048;
    float clock=GameTime*24000.0;
    if(nativeProgress){{
        int rootBlock=(digit(12)|(digit(13)<<7)|(digit(14)<<14)|(digit(15)<<21)|(digit(16)<<28))-33554432;
        float rootFraction=float(digit(17)|(digit(18)<<7)|(digit(19)<<14))/1048576.0;
        float originX=float(rootBlock-CameraBlockPos.x)+rootFraction+CameraOffset.x;
        clock=max(0.0,(position.x-originX)/16.0);
        position.x=originX;
    }}
    // Materialize the rounded float tick before subtracting a window origin.
    // A fused multiply/subtract can otherwise choose the previous loop at an exact tick.
    int wholeTick=int(clock);float partialTick=max(0.0,clock-float(wholeTick));
    int chosen=-1;float age=1e20;float duration=2.0;int generation=-1;
    int retained=-1;float retainedDelta=-1e20;float retainedDuration=1.0;int retainedGeneration=-1;
    for(int slot=0;slot<14;slot++){{
        if(slot>=(nativeProgress?(mapStride==1152?14:8):4))break;
        int header=slot*mapStride;
        int span=digit(header+7);if(span<1||span>8)continue;
        int start=nativeProgress?(digit(header+9)|(digit(header+10)<<7)|(digit(header+11)<<14)):(digit(header+4)|(digit(header+5)<<7)|(digit(header+6)<<14));
        int elapsed=wholeTick-start;if(elapsed<0)elapsed+=24000;
        if(!nativeProgress && elapsed>=12000)continue; // Future legacy slots are not a valid initial pose.
        float delta=nativeProgress?clock-float(start):float(elapsed)+partialTick;
        if(nativeProgress && delta<0.0){{
            // Processing/tick receipts do not certify a rendered frame. At low FPS,
            // vanilla can restart from an old lastProgress behind retired history.
            // Recover at the oldest retained committed boundary instead of disappearing.
            if(delta>=retainedDelta){{
                int nextGeneration=digit(header+20)|(digit(header+21)<<7)|(digit(header+22)<<14);
                if(delta>retainedDelta || nextGeneration>retainedGeneration){{
                    retained=slot;retainedDelta=delta;retainedDuration=float(span);retainedGeneration=nextGeneration;
                }}
            }}
            continue;
        }}
        int nextGeneration=nativeProgress?(digit(header+20)|(digit(header+21)<<7)|(digit(header+22)<<14)):0;
        if(delta<age || (delta==age && nextGeneration>generation)){{age=delta;chosen=slot;duration=float(span);generation=nextGeneration;}}
    }}
    if(chosen<0 && nativeProgress && retained>=0){{chosen=retained;age=0.0;duration=retainedDuration;}}
    if(chosen<0)return false;
    float t=clamp(age/duration,0.0,1.0);
    vec4 w=vec4(-4.5*(t-1.0/3.0)*(t-2.0/3.0)*(t-1.0),13.5*t*(t-2.0/3.0)*(t-1.0),-13.5*t*(t-1.0/3.0)*(t-1.0),4.5*t*(t-1.0/3.0)*(t-2.0/3.0));
    int cube=(vertex/24)*4;vec4 v=mapCubes[cube];int bone=int(v.w);
    if(nativeProgress && (digit(30)==1 || digit(30)==2 || digit(30)==3)){{
        int bit=bone*2;int base=digit(30)==3?{appearance_offset}:(digit(30)==2?16128:23);
        int flags=digit(base+bit/7)>>(bit%7);
        if(bit%7==6)flags|=digit(base+1+bit/7)<<1;
        if((flags&1)!=0)return false;
        mapHit=(flags>>1)&1;
    }}
    uint packedUv=mapUV[vertex/4][vertex%4];int face=int(packedUv>>{uv_bits_u+uv_bits_v}u);
    int corner=mapCorners[face][vertex%4];
    mat3 edges=mat3(mapCubes[cube+1].xyz,mapCubes[cube+2].xyz,mapCubes[cube+3].xyz);
    vec3 p=v.xyz+edges*vec3(corner&1,(corner>>1)&1,(corner>>2)&1)+mapOffsets[bone];
    int a=mapCorners[face][0],b=mapCorners[face][1],c=mapCorners[face][2];
    vec3 pa=edges*vec3(a&1,(a>>1)&1,(a>>2)&1),pb=edges*vec3(b&1,(b>>1)&1,(b>>2)&1),pc=edges*vec3(c&1,(c>>1)&1,(c>>2)&1);
    normal=normalize(cross(pb-pa,pc-pa));
    uv=vec2(packedUv&{(1<<uv_bits_u)-1}u,(packedUv>>{uv_bits_u}u)&{(1<<uv_bits_v)-1}u)/vec2({float(texture_width*uv_precision)},{float(texture_height*uv_precision)});
    int current=bone;
    for(int depth=0;depth<{hierarchy_depth};depth++){{
        if(current<0)break;
        float channels[9];
        for(int channel=0;channel<9;channel++)channels[channel]=mapChannel(chosen,current,channel,w);
        vec3 localPosition=vec3(channels[0],channels[1],channels[2]);
        vec3 rotation=vec3(channels[3],channels[4],channels[5]);
        vec3 scale=vec3(channels[6],channels[7],channels[8]);
        vec3 pivot=mapPivots[current];
        p=pivot+localPosition+rotateEuler(rotation,scale*(p-pivot));
        normal=rotateEuler(rotation,normal/scale);
        current=mapParents[current];
    }}
    p*=vec3(-{rig.scale:.12f},{rig.scale:.12f},-{rig.scale:.12f});
    normal=normalize(normal*vec3(-1,1,-1));
    if(nativeProgress && digit(chosen*mapStride+29)>=1){{
        int header=chosen*mapStride;
        int root=header+((digit(header+31)==1 || digit(header+31)==2)?(digit(header+34)|(digit(header+35)<<7)):2000);
        vec3 from=vec3(mapValue(root),mapValue(root+3),mapValue(root+6));
        vec3 to=vec3(mapValue(root+24),mapValue(root+27),mapValue(root+30));
        float translationScale=exp2(float(digit(header+29)-1));from*=translationScale;to*=translationScale;
        vec4 qa=vec4(mapValue(root+9),mapValue(root+12),mapValue(root+15),mapValue(root+18));
        vec4 qb=vec4(mapValue(root+33),mapValue(root+36),mapValue(root+39),mapValue(root+42));
        vec4 q=mapSlerp(qa,qb,t);float ratio=mix(mapValue(root+21),mapValue(root+45),t);
        p=mapRotateQuaternion(q,p*ratio)+mix(from,to,t);
        normal=mapRotateQuaternion(q,normal)*sign(ratio);
    }}
    position+=p;return true;
}}
'''+'''#else
bool mapPose(inout vec3 position,inout vec3 normal,out vec2 uv){uv=UV0;mapRuntime=0;mapHit=0;return true;}
#endif
'''
if contract:
    functions=functions.replace(f'uint packedUv=mapUV[vertex/4][vertex%4];int face=int(packedUv>>{uv_bits_u+uv_bits_v}u);','vec3 floatUv=mapVertexUV(vertex);int face=int(floatUv.z);')
    functions=functions.replace(f'uv=vec2(packedUv&{(1<<uv_bits_u)-1}u,(packedUv>>{uv_bits_u}u)&{(1<<uv_bits_v)-1}u)/vec2({float(texture_width*uv_precision)},{float(texture_height*uv_precision)});',f'uv=floatUv.xy/vec2({float(texture_width)},{float(texture_height)});')
def patch(source,old,new):
    if old not in source:raise ValueError(f'Vanilla 26.4 shader anchor not found: {old!r}')
    return source.replace(old,new)


# Patch the vanilla 26.4 entity shaders; finalize() adds the explicit locations 26.4 requires.
vertex=patch(core_source('entity.vsh'),'#version 330','#version 330\n#include <minecraft:globals.glsl>')
main=vertex[vertex.index('void main() {'):].replace('Position','mapPosition').replace('Normal','mapNormal')
main=main.replace('gl_mapPosition','gl_Position')
main=main.replace('void main() {','void main() { vec3 mapPosition=Position,mapNormal=Normal;vec2 mapUV;bool mapVisible=mapPose(mapPosition,mapNormal,mapUV);')
main=main.replace('texCoord0 = UV0;','texCoord0 = mapUV;')
main=main.rsplit('}',1)[0]+'// WSEE_MAP_POSE_CAPTURE\nif(!mapVisible)gl_Position=vec4(2,2,2,1);\n}\n'
vertex=vertex[:vertex.index('void main() {')]+functions+main
if args.sparse_native:
    from sparse_native_codec import shader
    vertex=shader(vertex)
if args.committed_floor:
    from committed_floor_shader import shader as committed_shader
    vertex=committed_shader(vertex,args.playback_lag+1)
if args.bounded_native:
    from bounded_native_shader import shader as bounded_shader
    vertex=bounded_shader(vertex)
if args.indexed_native:
    from indexed_native_codec import shader as indexed_shader
    vertex=indexed_shader(vertex)
if args.packed_native_samples:
    from packed_native_samples import shader as packed_shader
    vertex=packed_shader(vertex)
if args.native_expressions:
    from native_expression_shader import shader as expression_shader
    vertex=expression_shader(vertex,native_expressions)
if args.piecewise_native:
    from native_piecewise_shader import shader as piecewise_shader
    vertex=piecewise_shader(vertex)
if args.shared_native_channels:
    from shared_native_channels import shader as shared_shader
    vertex=shared_shader(vertex)
if args.orbit_clock:
    from native_orbit_clock_shader import shader as orbit_shader
    vertex=orbit_shader(vertex)
vertex=vertex.replace('(mapStride==1152?14:8)',f'(mapStride==1152?{dense_slots}:{native_slots})')
fragment=core_source('entity.fsh')
fragment=patch(fragment,'void main() {',guard+static_colors+'\n#else\nvec4 wseeStaticColor(ivec2 pixel){return vec4(1);}\n#endif\nflat in int mapRuntime;\nflat in int mapHit;\nvoid main() {')
fragment=patch(fragment,'vec4 color = texture(Sampler0, texCoord0);',f'vec4 color = mapRuntime==1?wseeStaticColor(ivec2(floor(texCoord0*vec2({float(texture_width)},{float(texture_height)})))):texture(Sampler0, texCoord0);')
fragment=patch(fragment,'color *= faceVertexColor * ColorModulator;','if(mapRuntime==1 && mapHit==1)color.rgb=floor(color.rgb*255.0*.7+vec3(76.5,0.0,0.0))/255.0;\n    color *= faceVertexColor * ColorModulator;')
# Every 26.4 text pipeline binds Sampler0, so the vertex stage may sample the map texture too.
text=patch(core_source('text.vsh'),'layout(location = 0) in vec3 Position;','uniform sampler2D Sampler0;\nlayout(location = 0) in vec3 Position;')
text=patch(text,'texCoord0 = UV0;',f'texCoord0 = UV0;if({marker})gl_Position=vec4(2,2,2,1);')
write(PACK/'assets/minecraft/shaders/core/entity.vsh',finalize(vertex,'entity','vsh'))
write(PACK/'assets/minecraft/shaders/core/entity.fsh',finalize(fragment,'entity','fsh'))
write(PACK/'assets/minecraft/shaders/core/text.vsh',finalize(text,'text','vsh'))
write(PACK/'pack.mcmeta',pack_mcmeta('WSEE native GPU animation, Minecraft 26.4.1'))
map_pose_json=json.dumps({'model':{'type':'minecraft:composite','models':[
    {'type':'minecraft:special','base':'worldseed:item/map_pose_base',
     'transformation':{'translation':[0,0,0],'left_rotation':q,'scale':[1,1,1],'right_rotation':[0,0,0,1]},
     'model':{'type':'minecraft:copper_golem_statue','texture':'minecraft:map/784322','pose':'standing'}} for q in carrier['quaternions']]}},separators=(',',':'))
channels=[]
for index in range(args.channels):
    item='map_pose' if index==0 else f'map_pose_{index+1}'
    write(PACK/f'assets/worldseed/items/{item}.json',map_pose_json if index==0 else map_pose_json.replace('map/784322',f'map/{784322+index}'))
    channels.append(dict(map_id=784322+index,item_model='worldseed:'+item))
write(PACK/'assets/worldseed/models/item/map_pose_base.json',json.dumps({'textures':{'particle':'minecraft:block/copper_block'},'display':{'fixed':{'rotation':[0,0,0],'translation':[0,0,0],'scale':[.000001]*3}}},separators=(',',':')))
clips={}
for clip in (() if contract else ('claw1','cont_smash')):
    source=Rig(BASE,BASE/f'gpu-pack/{clip}-rig-input.json');source.validate()
    windows=[]
    for tick in range(0,round(source.length*20),2):
        samples=local_samples(source,np.linspace(tick/20,(tick+2)/20,4))
        windows.append(base64.b64encode(encode(samples).tobytes()).decode())
    clips[clip]=dict(length_ticks=round(source.length*20),windows=windows)
write(OUT/'pose_windows.json',json.dumps(dict(map_id=784322,slot_bytes=2048,copies=copies,vertices=n,
      palette_ids=palette['ids'],clips=clips),separators=(',',':')))
zip_path=OUT/'runtime-pack.zip' if contract else BASE/'gpu-map-pose-probe.zip'
with zipfile.ZipFile(zip_path,'w',zipfile.ZIP_DEFLATED) as archive:
    for path in PACK.rglob('*'):
        if path.is_file():archive.write(path,path.relative_to(PACK))
print(json.dumps(dict(vertices=n,carrier_copies=copies,maximum_mesh_reconstruction_error=maximum_mesh_error,vertex_shader_bytes=len(vertex),fragment_shader_bytes=len(fragment),uv_storage=uv_storage if contract else "legacy-packed",
                     zip_bytes=zip_path.stat().st_size)))

# Explicit pack/runtime geometry contract; never infer the wire bone order from a HashMap.
bone_definitions=[]
for bone,name in enumerate(rig.names):
    vertices=np.array([d['localVertex'] for d in descriptors if d['boneIndex']==bone]).reshape(-1,3)*4+offsets[bone]*4
    if not len(vertices):vertices=np.array([pivots[bone]*4])
    low,high=vertices.min(axis=0),vertices.max(axis=0)
    probes=[[float((low,high)[x][0]),float((low,high)[y][1]),float((low,high)[z][2])]
            for x in range(2) for y in range(2) for z in range(2)]
    bone_definitions.append(dict(name=name,parent=rig.names[parents[bone]] if parents[bone]>=0 else None,
                                 pivot=(pivots[bone]*4).tolist(),offset=(offsets[bone]*4).tolist(),probes=probes))
write(OUT/'runtime_manifest.json',json.dumps(dict(version=1,native_progress=True,native_appearance=True,native_root=True,native_root_translation_exponent=6,native_orbit_clock=args.orbit_clock,native_integer_steps=args.orbit_clock,compact_native_pose=True,native_outline=False,dense_native_history=args.dense_history,sparse_native_pose=args.sparse_native,bounded_native_pose=args.bounded_native,native_committed_floor_ticks=args.playback_lag+1 if args.committed_floor else None,native_playback_lag_ticks=args.playback_lag,extended_native_rig=len(rig.names)>18 or args.indexed_native,indexed_native_pose=args.indexed_native,packed_native_samples=args.packed_native_samples,shared_native_channels=args.shared_native_channels,native_expressions=native_expressions,piecewise_native_pose=args.piecewise_native,piecewise_header_table=args.piecewise_native,native_fractional_steps=args.piecewise_native,native_hierarchy_depth=hierarchy_depth,model_id=contract['model_id'] if contract else 'toro_wither.bbmodel',scale=rig.scale,
                                               palette_ids=palette['ids'],bones=bone_definitions),separators=(',',':')))
# Baked rendering overrides item shaders; runtime maps override entity shaders. Keep both,
# along with the ordinary CPU models required for unsupported states and lifecycle fallback.
base=BASE/'gpu-handoff-showcase.zip'
if contract:
    write(OUT/'render-pack.json',json.dumps(dict(version=1,models=[dict(runtime_only=True,runtime_manifest='runtime_manifest.json',channels=channels)]),indent=2))
elif base.exists():
    with zipfile.ZipFile(base) as source,zipfile.ZipFile(BASE/'gpu-runtime-hybrid.zip','w',zipfile.ZIP_DEFLATED) as archive:
        replacements={str(p.relative_to(PACK)):p for p in PACK.rglob('*') if p.is_file() and p.name!='pack.mcmeta'}
        for name in source.namelist():
            if name not in replacements:archive.writestr(name,source.read(name))
        for name,path in replacements.items():archive.write(path,name)
    # Engine-level installation index; callers never construct a renderer per model.
    baked=json.loads((BASE/'gpu-pack/manifest.json').read_text())
    write(BASE/'gpu-render-pack.json',json.dumps(dict(version=1,models=[dict(
        manifest='gpu-pack/manifest.json',runtime_manifest='map-texture-probe/runtime_manifest.json',
        animations={name:name for name,clip in baked['clips'].items() if not clip.get('root_track') and clip.get('source_clip',name)==name},
        channels=channels)]),indent=2))
