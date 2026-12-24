#!/usr/bin/env python3
"""Continuous skeletal reference and geometry-aware animation quality metrics.

Uses generated geometry/curves, never fitted to the captured output. Unsupported
expressions fail closed. Endpoint validation against the Java engine is mandatory.
"""
import ast
from dataclasses import dataclass
import itertools
import json
import functools
import math
from pathlib import Path

import numpy as np
from scipy.spatial.transform import Rotation

DEGREE = float(np.float32(np.pi / 180))  # ModelMath's float constant
@functools.lru_cache(maxsize=4096)
def expression(value):
    return ast.parse(value, mode="eval").body


def constant(value, time=None):
    """Only arithmetic constants, including generated '-(-47.5)' expressions."""
    if isinstance(value, (float, int)):
        return float(value)
    def visit(node):
        if time is not None and isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name):
            if node.value.id in ("q", "query") and node.attr == "anim_time": return time
        if time is not None and isinstance(node, ast.Call) and len(node.args) == 1 and not node.keywords:
            fn = node.func
            if isinstance(fn, ast.Attribute) and isinstance(fn.value, ast.Name) and fn.value.id == "math":
                if fn.attr == "sin": return math.sin(math.radians(visit(node.args[0])))
                if fn.attr == "cos": return math.cos(math.radians(visit(node.args[0])))
        if isinstance(node, ast.Constant) and type(node.value) in (int, float):
            return float(node.value)
        if isinstance(node, ast.UnaryOp):
            if isinstance(node.op, ast.USub): return -visit(node.operand)
            if isinstance(node.op, ast.UAdd): return visit(node.operand)
        if isinstance(node, ast.BinOp):
            a, b = visit(node.left), visit(node.right)
            if isinstance(node.op, ast.Add): return a + b
            if isinstance(node.op, ast.Sub): return a - b
            if isinstance(node.op, ast.Mult): return a * b
            if isinstance(node.op, ast.Div): return a / b
        raise ValueError(f"Reference cannot evaluate dynamic expression: {value!r}")
    return visit(expression(value))


def vector(value, time=None):
    if isinstance(value, dict): value = [value[c] for c in "xyz"]
    return np.array([constant(v, time) for v in value], dtype=float)


class Curve:
    def __init__(self, data, fallback):
        self.fallback = np.array(fallback, float)
        self.keys = []
        for time, value in sorted(data.items(), key=lambda item: float(item[0])):
            if isinstance(value, list):
                pre = post = value; mode = "linear"
            else:
                values = value["post"]
                if isinstance(values[0], dict):
                    pre = values[0]; post = values[-1]
                else: pre = post = values
                mode = value.get("lerp_mode", "linear")
                if mode not in ("linear", "catmullrom", "step"):
                    raise ValueError(f"Unmodelled interpolation: {mode}")
            self.keys.append((float(time), pre, post, mode))

    def at(self, t):
        if not self.keys: return self.fallback.copy()
        k = self.keys
        i = 0
        while i + 1 < len(k) and k[i + 1][0] <= t: i += 1
        if t <= k[0][0] or i == len(k) - 1: return vector(k[i][1], t)
        a, b = k[i], k[i + 1]
        if a[3] == "step": return vector(a[2], t)
        u = (t - a[0]) / (b[0] - a[0]); p1, p2 = vector(a[2], t), vector(b[1], t)
        if "catmullrom" in (a[3], b[3]):
            p0, p3 = vector(k[max(0, i - 1)][2], t), vector(k[min(len(k) - 1, i + 2)][1], t)
            return .5 * (2*p1 + (-p0+p2)*u + (2*p0-5*p1+4*p2-p3)*u*u + (-p0+3*p1-3*p2+p3)*u*u*u)
        return p1 + (p2 - p1) * u


@dataclass
class Pose:
    translation: np.ndarray
    left: np.ndarray
    scale: np.ndarray
    right: np.ndarray

    def matrix(self):
        linear = Rotation.from_quat(self.left).as_matrix() @ (self.scale[:, :, None] * Rotation.from_quat(self.right).as_matrix())
        return np.concatenate((linear, self.translation[:, :, None]), axis=2)

    def wire(self):
        return Pose(*(getattr(self, field).astype(np.float32).astype(float) for field in self.__dataclass_fields__))


def slerp(a, b, u):
    a = a / np.linalg.norm(a, axis=-1, keepdims=True)
    b = b / np.linalg.norm(b, axis=-1, keepdims=True)
    dot = np.sum(a * b, axis=-1, keepdims=True)
    b = np.where(dot < 0, -b, b); dot = np.clip(np.abs(dot), 0, 1)
    angle = np.arccos(dot); sine = np.sin(angle)
    u = np.asarray(u)
    if u.ndim: u = u[..., None]
    safe = np.where(sine < 1e-7, 1, sine)
    mixed = np.sin((1-u)*angle)/safe*a + np.sin(u*angle)/safe*b
    mixed = np.where(sine < 1e-7, (1-u)*a+u*b, mixed)
    return mixed / np.linalg.norm(mixed, axis=-1, keepdims=True)


def blend(a, b, u):
    fraction = np.asarray(u)
    if fraction.ndim: fraction = fraction[..., None]
    return Pose(a.translation + (b.translation-a.translation)*fraction,
                slerp(a.left, b.left, u), a.scale+(b.scale-a.scale)*fraction,
                slerp(a.right, b.right, u))


def transform(matrix, points):
    return np.einsum("bij,bpj->bpi", matrix[:, :, :3], points) + matrix[:, None, :, 3]


class Rig:
    def __init__(self, root, endpoint_file):
        self.trace = json.loads(Path(endpoint_file).read_text())
        self.model = self.trace["model"]; self.animation = self.trace["animation"]
        self.scale = float(np.float32(self.trace["scale"]))
        directory = Path(root) / "models" / self.model
        geometry = json.loads((directory / "model.geo.json").read_text())["minecraft:geometry"][0]["bones"]
        clip = json.loads((directory / "model.animation.json").read_text())["animations"][self.animation]
        self.length = clip["animation_length"]
        mappings = json.loads((Path(root) / "mappings.json").read_text())
        self.names = sorted(self.trace["frames"][0]["bones"])
        self.index = {n: i for i, n in enumerate(self.names)}
        self.geometry = {b["name"]: b for b in geometry}
        self.offsets = {n: vector(mappings[self.model + "/" + n]["offset"]) for n in self.names}
        self.curves = {}
        for n in self.geometry:
            data = clip["bones"].get(n, {})
            self.curves[n] = [Curve(data.get(channel, {}), fallback) for channel, fallback in
                              [("rotation", [0, 0, 0]), ("position", [0, 0, 0]), ("scale", [1, 1, 1])]]
        self.points = []
        self.joints = []
        for name in self.names:
            bone = self.geometry[name]
            corners = []
            for cube in bone["cubes"]:
                origin, size = vector(cube["origin"]), vector(cube["size"])
                inflation = float(cube.get("inflate", 0))
                vertices = np.array(list(itertools.product(*zip(origin-inflation, origin+size+inflation))))
                pivot = vector(cube.get("pivot", [0, 0, 0]))
                rotation = Rotation.from_euler("xyz", vector(cube.get("rotation", [0, 0, 0])) * DEGREE)
                vertices = rotation.apply(vertices-pivot)+pivot
                corners.extend((vertices*np.array([-1, 1, 1])-self.offsets[name])/4)
            # Eight corners of an enclosing box conservatively bound every mesh vertex
            # under affine transform error. Ninth point measures the display origin separately.
            if not corners: corners = [np.zeros(3)]
            self.points.append([*itertools.product(*zip(np.min(corners, axis=0), np.max(corners, axis=0))), (0, 0, 0)])
            parent = bone.get("parent")
            while parent is not None and parent not in self.index:
                parent = self.geometry[parent].get("parent")
            if parent:
                pivot = vector(bone["pivot"]) * [-1, 1, 1]
                self.joints.append((name, self.index[parent], self.index[name],
                                    (pivot-self.offsets[parent])/4, (pivot-self.offsets[name])/4))
        self.points = np.array(self.points)

    def pose(self, time, yaw=0, origin=(0, 0, 0)):
        """Continuous authored curves composed through the skeleton; no temporal fitting."""
        matrices, rotations, scales = {}, {}, {}
        def bone(name):
            if name in matrices: return
            geo = self.geometry[name]; rotation, position, scale = [c.at(time) for c in self.curves[name]]
            rotation = (vector(geo.get("rotation", [0, 0, 0]))+rotation) * [-1, -1, 1]
            position = position * [-.25, .25, .25]
            pivot = vector(geo["pivot"]) * [-1, 1, 1]
            q = Rotation.from_euler("xyz", rotation * DEGREE)
            m = np.eye(4); m[:3, :3] = q.as_matrix() * scale[None, :]
            m[:3, 3] = pivot + position - m[:3, :3] @ pivot
            parent = geo.get("parent")
            if parent:
                bone(parent); m = matrices[parent] @ m
                q = rotations[parent] * q; scale = scales[parent] * scale
            matrices[name], rotations[name], scales[name] = m, q, scale
        global_rotation = Rotation.from_euler("y", -(180+yaw)*DEGREE)
        t, q, left, s, reference = [], [], [], [], []
        for name in self.names:
            bone(name)
            m = matrices[name]; offset = self.offsets[name]
            t.append(global_rotation.apply((m[:3, :3] @ offset + m[:3, 3]) / 4 * self.scale) + origin)
            s.append(scales[name]*self.scale)
            uniform = np.all(s[-1] == s[-1][0])
            q.append(((global_rotation*rotations[name]) if uniform else rotations[name]).as_quat())
            left.append([0., 0., 0., 1.] if uniform else global_rotation.as_quat())
            # Ideal hierarchical affine transform, including any scale/rotation shear.
            linear = global_rotation.as_matrix() @ m[:3, :3] * self.scale
            reference.append(np.column_stack((linear, t[-1])))
        pose = Pose(np.array(t), np.array(left), np.array(s), np.array(q))
        return pose, np.array(reference)

    def errors(self, actual, reference):
        distances = np.linalg.norm(transform(actual, self.points)-transform(reference, self.points), axis=2)
        closure, raw = [], []
        for _, parent, child, a, b in self.joints:
            def delta(m): return m[child, :, :3] @ b + m[child, :, 3] - m[parent, :, :3] @ a - m[parent, :, 3]
            closure.append(np.linalg.norm(delta(actual)-delta(reference)))
            raw.append(np.linalg.norm(delta(actual)))
        return distances[:, :8].max(axis=1), distances[:, 8], np.array(closure), np.array(raw)

    def validate(self):
        maximum = 0.
        for frame in self.trace["frames"]:
            target, reference = self.pose(frame["tick"] / 20)
            data = [frame["bones"][n] for n in self.names]
            engine = Pose(*(np.array([b[field] for b in data]) for field in Pose.__dataclass_fields__))
            error = np.max(np.abs(transform(engine.matrix(), self.points)-transform(target.matrix(), self.points)))
            maximum = max(maximum, error)
        if maximum > 2e-5:
            raise ValueError(f"Reference differs from engine endpoints by {maximum} blocks")
        return maximum


if __name__ == "__main__":
    for kind in (0, 1):
        rig = Rig("build/performance", f"build/performance/quality-{kind}-endpoints.json")
        print(rig.model, len(rig.names), "bones", len(rig.joints), "connections", "endpoint max", rig.validate())
