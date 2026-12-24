package showcase;

import net.minestom.server.coordinate.Vec;

import java.util.ArrayList;
import java.util.List;

/** Long camera moves: places to be at certain beats, joined into one smooth path. */
final class Takes {
    /** Where the camera is at a beat, and what it looks at. */
    private record Key(int beat, Vec eye, Vec target) {}

    private final List<Key> keys = new ArrayList<>();

    Takes at(int beat, double x, double y, double z, double tx, double ty, double tz) {
        keys.add(new Key(beat, new Vec(x, y, z), new Vec(tx, ty, tz)));
        return this;
    }

    private boolean still;
    /** It comes to rest at its last place. */
    Takes still() { still = true; return this; }
    /** The same move up to a beat, to go on in another way from there. */
    Takes until(int beat) {
        Takes part = new Takes();
        for (Key key : keys) if (key.beat < beat - 10) part.keys.add(key);
        View here = view(beat);
        part.keys.add(new Key(beat, here.eye, here.target));
        return part;
    }

    int from() { return keys.getFirst().beat; }
    int to() { return keys.getLast().beat; }

    record View(Vec eye, Vec target) {}

    View view(double beat) {
        int i = 0;
        while (i < keys.size() - 2 && beat >= keys.get(i + 1).beat) i++;
        Key a = keys.get(i), b = keys.get(i + 1);
        double span = b.beat - a.beat, t = Math.max(0, Math.min(1, (beat - a.beat) / span));
        return new View(curve(i, t, span, true), curve(i, t, span, false));
    }

    private Vec place(int i, boolean eye) { return eye ? keys.get(i).eye : keys.get(i).target; }

    /** The speed through a place: between the speeds of the stretches on either side, never above either by much. */
    private Vec speed(int i, boolean eye) {
        int last = keys.size() - 1;
        if (i == 0) return place(1, eye).sub(place(0, eye)).div(keys.get(1).beat - keys.get(0).beat).mul(0.6);
        if (i == last && still) return Vec.ZERO;
        if (i == last) return place(last, eye).sub(place(last - 1, eye)).div(keys.get(last).beat - keys.get(last - 1).beat).mul(0.8);
        double before = keys.get(i).beat - keys.get(i - 1).beat, after = keys.get(i + 1).beat - keys.get(i).beat;
        Vec in = place(i, eye).sub(place(i - 1, eye)).div(before), out = place(i + 1, eye).sub(place(i, eye)).div(after);
        // Weighted towards the shorter stretch, as a non-uniform Catmull-Rom spline is.
        return in.mul(after / (before + after)).add(out.mul(before / (before + after)));
    }

    private Vec curve(int i, double t, double span, boolean eye) {
        Vec p = place(i, eye), q = place(i + 1, eye), u = speed(i, eye).mul(span), v = speed(i + 1, eye).mul(span);
        double t2 = t * t, t3 = t2 * t;
        return p.mul(2 * t3 - 3 * t2 + 1).add(u.mul(t3 - 2 * t2 + t)).add(q.mul(3 * t2 - 2 * t3)).add(v.mul(t3 - t2));
    }
}
