#!/usr/bin/env python3
"""Build a native-outline resource pack and automatic API index.

Requires the native_outline capability and Y-anchor header (bytes4..6 /512).
Preserves the existing baked GPU and ordinary CPU assets in the same pack.
Accepts generic exported packs with --source; defaults to the legacy Wither fixture.
"""
import argparse,json,os,shutil,tempfile,zipfile
from pathlib import Path
import numpy as np
from outline_carrier import carrier,fragment_uv
from native_map_layout import NativeMapLayout
from carrier_directory import compact_outline_directory
from vanilla_shaders import core_source, finalize

root=Path(__file__).resolve().parent.parent
base = root / 'build/performance'


def build_outline(source, out, destination, args):
    pack = out / 'pack'
    manifest=json.loads((source/'runtime_manifest.json').read_text())
    if manifest.get('native_outline'):raise ValueError('--source already uses an outline-safe carrier; use the original runtime pack')
    if not manifest.get('native_progress'):raise ValueError('--source requires native_progress')
    generic=(source/'model_contract.json').exists()
    metadata=json.loads((source/'model_contract.json' if generic else base/'gpu-pack/cont_smash-metadata.json').read_text())
    descriptors=metadata['descriptors']
    texture_alpha = None
    if generic:
        from PIL import Image
        from static_texture_shader import generate_outline_mask
        with Image.open(source/'runtime_texture.png') as texture:
            texture_size = texture.size
            texture_alpha = np.asarray(texture.convert('RGBA'))[:, :, 3] != 0
        # This pass only consumes alpha!=0. Keep RGB in the ordinary entity shader;
        # the outline color comes from the model/bone glow and ColorModulator.
        static_colors,_=generate_outline_mask(source/'runtime_texture.png')
    else:
        texture_size=(512,512);static_colors=(source/'static_color_vector.glsl').read_text()
    copies=(len(descriptors)+215)//216
    shutil.copytree(source/'pack',pack,dirs_exist_ok=True)
    shader_dir=pack/'assets/minecraft/shaders/core'
    uvcode,faces=fragment_uv(descriptors,texture_size,fractional=generic,compact=generic)
    # Generic models draw from a face-packed carrier (only visible faces, largest first) and
    # switch to the cube-packed carrier, stored in the copies after it, while they glow: the
    # outline pass can only identify corners. See face_carrier.py.
    face_copies=0;packed_faces=None;face_lod=None
    if generic and not os.environ.get('WSEE_CUBE_CARRIER'):  # WSEE_CUBE_CARRIER=1: old whole-cube carrier
        import face_carrier
        visible=face_carrier.pair_faces(face_carrier.model_faces(descriptors,faces,texture_alpha=texture_alpha))
        face_copies,packed_faces=face_carrier.face_table(visible,faces)
        face_lod=face_carrier.detail_levels(visible)
    tags=carrier(face_copies+copies)
    order=['down','up','west','north','east','south']
    full=np.full((copies*72,6),-1,dtype=int);canonical=np.full(copies*72,-1,dtype=int)
    for index,d in enumerate(descriptors):
        x,y,z=faces[d['face']][d['vertex']];identity=(index//24)*8+x+2*y+4*z
        canonical[identity]=index;full[identity,order.index(d['face'])]=index
    helper=tags['shader']
    from outline_vertex_tables import outline_vertex_shader
    helper+=outline_vertex_shader(canonical,full,identity_offset=face_copies*72,packed_faces=packed_faces)
    helper+='const vec3 outlineNormals[]=vec3[]('+','.join('vec3('+','.join(f'{v:.10f}' for v in row)+')' for row in tags['normal_tags'])+');\n'
    helper+='''
int outlineCanonical=-1;
float outlineAnchorY(){
    int value=digit(4)|(digit(5)<<7)|(digit(6)<<14);
    return float(value-1048576)/512.0-float(CameraBlockPos.y)+CameraOffset.y;
}
int outlineVertex(inout vec3 position){
    if(digit(8)<2 || digit(8)>6)return -1;
    outlineCanonical=outlineIdentity(position,outlineAnchorY());
    if(outlineCanonical<0)return -1;
#ifdef WSEE_OUTLINE_PASS
    return outlineCornerVertex(outlineCanonical);
#else
    int face=-1;float best=.95;
    for(int i=0;i<6;i++){float score=dot(normalize(Normal),outlineNormals[i]);if(score>best){best=score;face=i;}}
    return face<0?-1:outlineFaceVertex(outlineCanonical,face);
#endif
}
'''
    vertex=(source/'pack/assets/minecraft/shaders/core/entity.vsh').read_text()
    # Reserve a negotiated color table before the existing appearance tail. Keep six
    # legacy windows, enough for floor-bounded step history; larger rigs retain the
    # uniform-outline contract until a partitioned transport is available.
    layout = NativeMapLayout.for_bones(len(manifest['bones']))
    appearance_offset = layout.appearance_offset
    glow_offset = layout.glow_offset
    bone_glow=glow_offset>=6*2048
    if bone_glow:
        vertex=vertex.replace(f'(mapStride==1152?{appearance_offset//1152}:{appearance_offset//2048})',f'(mapStride==1152?{glow_offset//1152}:{glow_offset//2048})')
        vertex=vertex.replace('flat out int mapRuntime;','flat out int mapRuntime;\nvec3 nativeBoneGlowColor=vec3(1.0);')
        needle='int bone=int(v.w);'
        if needle not in vertex:raise ValueError('Unknown native bone selector')
        vertex=vertex.replace(needle,needle+f'''
#ifdef WSEE_OUTLINE_PASS
    int glowAt={glow_offset}+bone*4;
    int glowCode=digit(glowAt)|(digit(glowAt+1)<<7)|(digit(glowAt+2)<<14)|(digit(glowAt+3)<<21);
    if((glowCode&16777216)==0)return false;
    nativeBoneGlowColor=vec3((glowCode>>16)&255,(glowCode>>8)&255,glowCode&255)/255.0;
#endif
''')

    # digit() is defined before insertion; helper calls it, unlike the prototype's
    # standalone uniform anchor. Function declaration order matters in GLSL330.
    start=vertex.index('float mapValue(')
    vertex=vertex[:start]+helper+vertex[start:]
    vertex=vertex.replace('mapVertexIndex=carrierVertex();','mapVertexIndex=outlineVertex(position);')
    (shader_dir/'entity.vsh').write_text(finalize(vertex,'entity','vsh'))
    functions='flat out int mapRuntime;'+vertex.split('flat out int mapRuntime;',1)[1].split('void main() {',1)[0]
    outline_main='''void main(){vec3 p=Position,n=Normal;vec2 uv;bool visible=mapPose(p,n,uv);
    // The model cube, not the carrier cube: glow carriers sit after the face-packed copies.
    int corner=max(0,outlineCanonical)%8;outlineCube=max(0,mapVertexIndex)/24;
    outlineCorner=vec3(corner&1,(corner>>1)&1,(corner>>2)&1);
    gl_Position=visible?ProjMat*ModelViewMat*vec4(p,1):vec4(2,2,2,1);
    vertexColor=Color;texCoord0=UV0;
}
'''
    # Preserve the baked GPU outline pipeline for other existing API users in the
    # same pack. A runtime-map marker selects the native path; atlas models keep
    # their original implementation, including its texture descriptor decoding.
    legacy=core_source('rendertype_outline.vsh') if generic else (base/'gpu-pack/pack/assets/minecraft/shaders/core/rendertype_outline.vsh').read_text()
    if generic:legacy=legacy.replace('#version 330','#version 330\n#include <minecraft:globals.glsl>\nuniform sampler2D Sampler0;\nconst vec3 Normal=vec3(0);')
    legacy=legacy.replace('void main()', 'void legacyOutlineMain()',1)
    native_functions=functions.replace('uniform sampler2D Sampler0;','')
    declarations='\n#define PER_FACE_LIGHTING\n#define ALPHA_CUTOUT .1\n#define WSEE_OUTLINE_PASS\nout vec3 outlineCorner;flat out int outlineCube;\n'
    outline=legacy+'\n'+declarations+native_functions+outline_main
    outline=outline.replace('int corner=max(0,outlineCanonical)%8;',
                            'if(mapRuntime==0){legacyOutlineMain();return;}int corner=max(0,outlineCanonical)%8;')
    if bone_glow:outline=outline.replace('vertexColor=Color;texCoord0=UV0;','vertexColor=vec4(nativeBoneGlowColor,1.0);texCoord0=UV0;')
    (shader_dir/'rendertype_outline.vsh').write_text(finalize(compact_outline_directory(outline),'rendertype_outline','vsh'))
    fragment='''#version 330
#include <minecraft:dynamictransforms.glsl>
uniform sampler2D Sampler0;
in vec4 vertexColor;in vec2 texCoord0;
in vec3 outlineCorner;flat in int outlineCube;flat in int mapRuntime;
out vec4 fragColor;
'''+uvcode+static_colors+'''
void main(){
    vec2 outlinePixel=mapRuntime==1?outlineTextureUV(outlineCube,outlineCorner)*512.0:vec2(0.0);
    if(outlinePixel.x<0.0)discard;
    vec4 color=mapRuntime==1?wseeStaticColor(ivec2(floor(outlinePixel))):texture(Sampler0,texCoord0);
    if(color.a==0.0)discard;
    fragColor=vec4(ColorModulator.rgb*vertexColor.rgb,ColorModulator.a);
}
'''
    fragment=fragment.replace('outlineCorner)*512.0','outlineCorner)*vec2('+str(float(texture_size[0]))+','+str(float(texture_size[1]))+')')
    (shader_dir/'rendertype_outline.fsh').write_text(finalize(fragment,'rendertype_outline','fsh'))
    def carrier_item(transforms):
        return json.dumps({'model':{'type':'minecraft:composite','models':[
            {'type':'minecraft:special','base':'worldseed:item/map_pose_base','transformation':transform,
             'model':{'type':'minecraft:copper_golem_statue','texture':'minecraft:map/784322','pose':'standing'}} for transform in transforms]}})
    if face_copies:
        (pack/'assets/worldseed/items/map_pose.json').write_text(carrier_item(tags['transforms'][:face_copies]))
        (pack/'assets/worldseed/items/map_pose_glow.json').write_text(carrier_item(tags['transforms'][face_copies:]))
    else:
        (pack/'assets/worldseed/items/map_pose.json').write_text(carrier_item(tags['transforms']))
    (pack/'assets/worldseed/models/item/map_pose_base.json').write_text(json.dumps({'textures':{'particle':'minecraft:block/copper_block'},'display':{'fixed':{'rotation':[0,0,0],'translation':[0,0,0],'scale':[1,1,1]}}}))
    manifest['native_outline']=True
    if face_copies:manifest['native_face_carrier']=dict(face_copies=face_copies,cube_copies=copies,detail_levels=face_lod)
    manifest['native_bone_glow']=bone_glow
    if bone_glow:manifest['native_bone_glow_offset']=glow_offset
    if args.dense_history:
        if 'int mapStride=2048;' not in vertex:raise ValueError('Rebuild map-texture-probe shaders before enabling dense history')
        manifest['dense_native_history']=True
    (out/'runtime_manifest.json').write_text(json.dumps(manifest,indent=2))
    model_definition=(pack/'assets/worldseed/items/map_pose.json').read_text()
    channels=[]
    for index in range(args.channels):
        item='map_pose' if index==0 else f'map_pose_{index+1}'
        if index:(pack/f'assets/worldseed/items/{item}.json').write_text(model_definition.replace('map/784322',f'map/{784322+index}'))
        channels.append(dict(map_id=784322+index,item_model='worldseed:'+item))
    if generic:
        index=dict(version=1,models=[dict(runtime_only=True,runtime_manifest='runtime_manifest.json',channels=channels)])
        for name in ('model_contract.json','pose_windows.json','runtime_texture.png'):
            shutil.copy2(source/name,out/name)
    else:
        index=json.loads((base/'gpu-render-pack.json').read_text())
        for entry in index['models']:
            entry['manifest']=os.path.relpath(base/entry['manifest'],destination)
            entry['runtime_manifest']='runtime_manifest.json';entry['channels']=channels
    (out/'render-pack.json').write_text(json.dumps(index,indent=2))
    with zipfile.ZipFile(out/'resource-pack.zip','w',zipfile.ZIP_DEFLATED) as target:
        replacements={str(path.relative_to(pack)) for path in pack.rglob('*') if path.is_file()}
        if not generic:
            with zipfile.ZipFile(base/'gpu-runtime-hybrid.zip') as original:
                for name in original.namelist():
                    if name not in replacements:target.writestr(name,original.read(name))
        for path in pack.rglob('*'):
            if path.is_file():target.write(path,path.relative_to(pack))
    return len(descriptors), generic


def publish_outline(source, destination, args):
    source = source.resolve()
    destination = destination.resolve()
    if destination.is_relative_to((source / 'pack').resolve()) or source.is_relative_to(destination):
        raise ValueError('Output overlaps the source pack')
    destination.mkdir(parents=True, exist_ok=True)
    lock = destination / '.outline-build.lock'
    try:
        lock.mkdir()
    except FileExistsError as error:
        raise ValueError(f'Outline build lock already exists: {lock}') from error
    try:
        manifest_path = destination / 'runtime_manifest.json'
        if (destination / 'pack').exists():
            if not manifest_path.is_file() or not json.loads(manifest_path.read_text()).get('native_outline'):
                raise ValueError('Output already contains a different pack')
        with tempfile.TemporaryDirectory(dir=destination) as temporary:
            staging = Path(temporary)
            output = staging / 'new'
            result = build_outline(source, output, destination, args)
            backup = staging / 'previous'
            backup.mkdir()
            installed = []
            saved = []
            try:
                names = {entry.name for entry in output.iterdir()}
                if manifest_path.exists():
                    names.update(('model_contract.json', 'runtime_texture.png', 'pose_windows.json'))
                for name in sorted(names):
                    target = destination / name
                    entry = output / name
                    if target.exists() or target.is_symlink():
                        target.rename(backup / entry.name)
                        saved.append(entry.name)
                    if entry.exists():
                        entry.rename(target)
                        installed.append(entry.name)
            except BaseException:
                for name in reversed(installed):
                    (destination / name).rename(output / name)
                for name in reversed(saved):
                    (backup / name).rename(destination / name)
                raise
            return result
    finally:
        lock.rmdir()


if __name__ == '__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source',type=Path,help='Generated runtime pack directory (generic or legacy)')
    parser.add_argument('--out',type=Path,default=root/'build/performance/native-outline-pack')
    parser.add_argument('--channels',type=int,default=256,help='Reserved simultaneous native models (1..1024, default 256)')
    parser.add_argument('--dense-history',action='store_true',help='Opt into 14 compact 1152-byte native history slots; shader also supports the legacy layout')
    args = parser.parse_args()
    if not 1 <= args.channels <= 1024:
        parser.error('--channels must be between 1 and 1024')
    vertices, generic = publish_outline(args.source or base / 'map-texture-probe', args.out, args)
    print(json.dumps(dict(resource_pack=str(args.out / 'resource-pack.zip'),
                          index=str(args.out / 'render-pack.json'), native_outline=True,
                          channels=args.channels, vertices=vertices, generic=generic)))
