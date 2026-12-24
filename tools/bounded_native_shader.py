"""Optional conservative native sphere rejection for vanilla GLSL330 pipelines."""


def shader(source):
    if 'int sparsePop(' not in source:
        raise ValueError('Native bounds require the sparse decoder')
    source = source.replace('digit(31)==2 || digit(31)==4', 'digit(31)==2 || digit(31)==4 || digit(31)==6')
    source = source.replace('format==3 || format==4', 'format==3 || format==4 || format==5 || format==6')
    source = source.replace('digit(header+31)<=4', 'digit(header+31)<=6')
    helper = '''
// Test side planes only: conservative for vanilla depth conventions and outline
// projections. A sphere intersecting any edge is retained, including behind-eye
// geometry that can still cross the visible frustum. No native clock is changed.
bool mapBoundVisible(vec3 center,float radius){
    mat4 clip=ProjMat*ModelViewMat;
    for(int axis=0;axis<2;axis++){
        for(int side=-1;side<=1;side+=2){
            vec4 plane=vec4(clip[0][3]+float(side)*clip[0][axis],
                            clip[1][3]+float(side)*clip[1][axis],
                            clip[2][3]+float(side)*clip[2][axis],
                            clip[3][3]+float(side)*clip[3][axis]);
            float extent=length(plane.xyz);
            if(dot(plane,vec4(center,1.0)) < -radius*extent)return false;
        }
    }
    return true;
}
'''
    source = source.replace('bool mapPose(', helper + 'bool mapPose(', 1)
    needle = '    if(chosen<0)return false;'
    if needle not in source:
        raise ValueError('Unsupported window selection source')
    source = source.replace(needle, needle + '''
    if(nativeProgress){
        int header=chosen*mapStride,format=digit(header+31);
        if(format==5 || format==6){
            int length=digit(header+32)|(digit(header+33)<<7);
            int at=header+length-3;
            float radius=float(digit(at)|(digit(at+1)<<7)|(digit(at+2)<<14))/256.0;
            if(radius>0.0 && !mapBoundVisible(position,radius))return false;
        }
    }
''', 1)
    return source
