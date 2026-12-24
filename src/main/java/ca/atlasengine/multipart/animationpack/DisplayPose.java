package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;

import java.util.Arrays;
import java.util.Objects;

/** Immutable affine pose expressed in vanilla display T * L * S * R form. */
@org.jetbrains.annotations.ApiStatus.Internal
public record DisplayPose(Vec translation, float[] left, Vec scale, float[] right) {
    public DisplayPose { left = left.clone(); right = right.clone(); }
    @Override public float[] left() { return left.clone(); }
    @Override public float[] right() { return right.clone(); }
    @Override public boolean equals(Object o) {
        return o instanceof DisplayPose other
                && Objects.equals(translation, other.translation)
                && Objects.equals(scale, other.scale)
                && Arrays.equals(left, other.left)
                && Arrays.equals(right, other.right);
    }
    @Override public int hashCode() {
        int result = Objects.hash(translation, scale);
        result = 31 * result + Arrays.hashCode(left);
        result = 31 * result + Arrays.hashCode(right);
        return result;
    }
    public void apply(ItemDisplayMeta meta) {
        meta.setTranslation(translation); meta.setLeftRotation(left.clone());
        meta.setScale(scale); meta.setRightRotation(right.clone());
    }
    /** The same factors with the translation moved by {@code delta}. */
    DisplayPose translated(net.minestom.server.coordinate.Point delta) {
        return new DisplayPose(translation.add(delta), left, scale, right);
    }

    /** Jacobi SVD. Signed singular values keep both quaternion factors proper rotations. */
    public static DisplayPose fromAffine(double[] affine) {
        if (affine.length != 12) throw new IllegalArgumentException("Expected 3x4 affine");
        double[][] a = new double[3][3], v = {{1,0,0},{0,1,0},{0,0,1}};
        for (int i=0;i<3;i++) for (int j=0;j<4;j++) {
            if (!Double.isFinite(affine[i*4+j])) throw new IllegalArgumentException("Nonfinite pose");
            if (j<3) a[i][j]=affine[i*4+j];
        }
        // One-sided rotations diagonalize A^T A without squaring its condition number.
        for (int sweep=0;sweep<32;sweep++) {
            boolean changed=false;
            for (int p=0;p<2;p++) for (int q=p+1;q<3;q++) {
                double pp=0,qq=0,pq=0;
                for(int i=0;i<3;i++){pp+=a[i][p]*a[i][p];qq+=a[i][q]*a[i][q];pq+=a[i][p]*a[i][q];}
                if(Math.abs(pq)<=1e-13*Math.sqrt(pp*qq))continue;
                double tau=(qq-pp)/(2*pq),t=Math.copySign(1,tau)/(Math.abs(tau)+Math.hypot(1,tau));
                double c=1/Math.hypot(1,t),s=c*t;
                for(int i=0;i<3;i++) {
                    double x=a[i][p],y=a[i][q];a[i][p]=c*x-s*y;a[i][q]=s*x+c*y;
                    x=v[i][p];y=v[i][q];v[i][p]=c*x-s*y;v[i][q]=s*x+c*y;
                }
                changed=true;
            }
            if(!changed)break;
        }
        double[] scales=new double[3]; double[][] u=new double[3][3];
        boolean[] known=new boolean[3];
        for(int j=0;j<3;j++) {
            scales[j]=Math.sqrt(a[0][j]*a[0][j]+a[1][j]*a[1][j]+a[2][j]*a[2][j]);
            if(scales[j]>1e-12){known[j]=true;for(int i=0;i<3;i++)u[i][j]=a[i][j]/scales[j];}
        }
        // Complete an orthonormal basis for zero-scale axes, without changing the represented matrix.
        for(int j=0;j<3;j++) if(!known[j]) {
            double best=-1; double[] chosen=null;
            for(int axis=0;axis<3;axis++) {
                double[] candidate=new double[3];candidate[axis]=1;
                for(int k=0;k<3;k++)if(known[k]) {
                    double dot=0;for(int i=0;i<3;i++)dot+=candidate[i]*u[i][k];
                    for(int i=0;i<3;i++)candidate[i]-=dot*u[i][k];
                }
                double norm=candidate[0]*candidate[0]+candidate[1]*candidate[1]+candidate[2]*candidate[2];
                if(norm>best){best=norm;chosen=candidate;}
            }
            for(int i=0;i<3;i++)u[i][j]=chosen[i]/Math.sqrt(best);
            known[j]=true;
        }
        if(determinant(u)<0){scales[2]=-scales[2];for(int i=0;i<3;i++)u[i][2]=-u[i][2];}
        if(determinant(v)<0){scales[2]=-scales[2];for(int i=0;i<3;i++)v[i][2]=-v[i][2];}
        double[][] vt=new double[3][3];for(int i=0;i<3;i++)for(int j=0;j<3;j++)vt[i][j]=v[j][i];
        return new DisplayPose(new Vec(affine[3],affine[7],affine[11]),quaternion(u),
                new Vec(scales[0],scales[1],scales[2]),quaternion(vt));
    }
    private static double determinant(double[][] m) {
        return m[0][0]*(m[1][1]*m[2][2]-m[1][2]*m[2][1])-m[0][1]*(m[1][0]*m[2][2]-m[1][2]*m[2][0])+m[0][2]*(m[1][0]*m[2][1]-m[1][1]*m[2][0]);
    }
    private static float[] quaternion(double[][] m) {
        double[] q=new double[4];double trace=m[0][0]+m[1][1]+m[2][2];
        if(trace>0){double s=Math.sqrt(trace+1)*2;q[3]=s/4;q[0]=(m[2][1]-m[1][2])/s;q[1]=(m[0][2]-m[2][0])/s;q[2]=(m[1][0]-m[0][1])/s;}
        else {
            int i=m[1][1]>m[0][0]?1:0;if(m[2][2]>m[i][i])i=2;
            int j=(i+1)%3,k=(i+2)%3;double s=Math.sqrt(1+m[i][i]-m[j][j]-m[k][k])*2;
            q[i]=s/4;q[j]=(m[j][i]+m[i][j])/s;q[k]=(m[k][i]+m[i][k])/s;q[3]=(m[k][j]-m[j][k])/s;
        }
        double n=Math.sqrt(q[0]*q[0]+q[1]*q[1]+q[2]*q[2]+q[3]*q[3]);
        return new float[]{(float)(q[0]/n),(float)(q[1]/n),(float)(q[2]/n),(float)(q[3]/n)};
    }
}
