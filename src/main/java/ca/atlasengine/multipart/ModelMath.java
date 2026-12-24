package ca.atlasengine.multipart;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;

public class ModelMath {
    private static final double DEGREE = Math.PI / 180.0;
    private static final double RADIAN = 180.0 / Math.PI;

    static Point toRadians(Point vector) {
        return vector.mul(DEGREE);
    }

    static Point toDegrees(Point vector) {
        return vector.mul(RADIAN);
    }

    public static Point rotate(Point vector, Point rotation) {
        double rotX = rotation.x() * DEGREE;
        double rotY = rotation.y() * DEGREE;
        double rotZ = rotation.z() * DEGREE;

        double cosX = Math.cos(rotX);
        double sinX = Math.sin(rotX);
        double cosY = Math.cos(rotY);
        double sinY = Math.sin(rotY);
        double cosZ = Math.cos(rotZ);
        double sinZ = Math.sin(rotZ);

        // Combined Rz * Ry * Rx matrix applied directly to vector without intermediate allocations.
        double x = vector.x();
        double y = vector.y();
        double z = vector.z();

        double m00 = cosZ * cosY;
        double m01 = cosZ * sinY * sinX - sinZ * cosX;
        double m02 = cosZ * sinY * cosX + sinZ * sinX;

        double m10 = sinZ * cosY;
        double m11 = sinZ * sinY * sinX + cosZ * cosX;
        double m12 = sinZ * sinY * cosX - cosZ * sinX;

        double m20 = -sinY;
        double m21 = cosY * sinX;
        double m22 = cosY * cosX;

        return new Vec(
                x * m00 + y * m01 + z * m02,
                x * m10 + y * m11 + z * m12,
                x * m20 + y * m21 + z * m22
        );
    }
}
