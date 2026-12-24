"""Compact local transforms for GPU hierarchical crossfades (fast loops stay affine)."""
import numpy as np
from animation_quality import DEGREE


def hierarchy(rig):
    parents=[];pivots=[];offsets=[]
    for name in rig.names:
        parent=rig.geometry[name].get('parent')
        while parent is not None and parent not in rig.index:parent=rig.geometry[parent].get('parent')
        parents.append(rig.index[parent] if parent else -1)
        pivots.append(np.asarray(rig.geometry[name]['pivot'],float)*[-1,1,1]/4)
        offsets.append(rig.offsets[name]/4)
    return np.array(parents),np.array(pivots),np.array(offsets)


def local_samples(rig, times):
    # Preserve unwrapped authored Euler angles: recovering them from matrices would lose spins.
    result=[]
    for time in np.atleast_1d(times):
        bones=[]
        for name in rig.names:
            parent=rig.geometry[name].get('parent')
            if parent and parent not in rig.index:
                raise ValueError('GPU crossfade needs every animated ancestor in the shared hierarchy')
            rotation,position,scale=[curve.at(float(time)) for curve in rig.curves[name]]
            base=np.asarray(rig.geometry[name].get('rotation',[0,0,0]),float)
            bones.append(np.r_[position*[-.25,.25,.25]/4,(base+rotation)*[-1,-1,1]*DEGREE,scale])
        result.append(bones)
    return np.asarray(result)
