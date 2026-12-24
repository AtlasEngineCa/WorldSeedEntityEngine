package ca.atlasengine.multipart.model_bones;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;

/** Reusable affine transform: rotation * scale about a pivot, followed by translation. */
final class BoneTransform {
    private final double[] m = new double[12];

    void set(Point rotation, Point scale, Point pivot, Point translation) {
        double radians = Math.PI / 180.0; // Same conversion as ModelMath.
        double cx = Math.cos(rotation.x() * radians), sx = Math.sin(rotation.x() * radians);
        double cy = Math.cos(rotation.y() * radians), sy = Math.sin(rotation.y() * radians);
        double cz = Math.cos(rotation.z() * radians), sz = Math.sin(rotation.z() * radians);
        m[0] = cz * cy * scale.x();
        m[1] = (cz * sy * sx - sz * cx) * scale.y();
        m[2] = (cz * sy * cx + sz * sx) * scale.z();
        m[4] = sz * cy * scale.x();
        m[5] = (sz * sy * sx + cz * cx) * scale.y();
        m[6] = (sz * sy * cx - cz * sx) * scale.z();
        m[8] = -sy * scale.x();
        m[9] = cy * sx * scale.y();
        m[10] = cy * cx * scale.z();
        m[3] = pivot.x() + translation.x() - m[0] * pivot.x() - m[1] * pivot.y() - m[2] * pivot.z();
        m[7] = pivot.y() + translation.y() - m[4] * pivot.x() - m[5] * pivot.y() - m[6] * pivot.z();
        m[11] = pivot.z() + translation.z() - m[8] * pivot.x() - m[9] * pivot.y() - m[10] * pivot.z();
    }

    void set(BoneTransform other) { System.arraycopy(other.m, 0, m, 0, 12); }

    void multiply(BoneTransform local, BoneTransform result) {
        double[] b = local.m, r = result.m;
        for (int row = 0; row < 12; row += 4) {
            for (int col = 0; col < 3; col++)
                r[row + col] = m[row] * b[col] + m[row + 1] * b[4 + col] + m[row + 2] * b[8 + col];
            r[row + 3] = m[row] * b[3] + m[row + 1] * b[7] + m[row + 2] * b[11] + m[row + 3];
        }
    }

    Point apply(Point p) {
        return new Vec(m[0] * p.x() + m[1] * p.y() + m[2] * p.z() + m[3],
                m[4] * p.x() + m[5] * p.y() + m[6] * p.z() + m[7],
                m[8] * p.x() + m[9] * p.y() + m[10] * p.z() + m[11]);
    }

    /** One output coordinate of {@link #apply}, without allocating a Vec. */
    private double row(int row,Point p) {
        return m[row]*p.x()+m[row+1]*p.y()+m[row+2]*p.z()+m[row+3];
    }

    double distanceSquared(BoneTransform other,Point p) {
        double total=0;
        for(int row=0;row<12;row+=4) {
            double d=row(row,p)-other.row(row,p);total+=d*d;
        }
        return total;
    }
    double jointDistanceSquared(BoneTransform parent,BoneTransform other,BoneTransform otherParent,Point p) {
        double total=0;
        for(int row=0;row<12;row+=4) {
            double a=row(row,p),b=parent.row(row,p),c=other.row(row,p),d=otherParent.row(row,p);
            double delta=(a-b)-(c-d);total+=delta*delta;
        }
        return total;
    }
}
