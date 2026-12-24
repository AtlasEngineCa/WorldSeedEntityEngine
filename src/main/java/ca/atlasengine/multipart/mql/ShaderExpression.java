package ca.atlasengine.multipart.mql;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** One deterministic MoLang expression plus an affine contribution, evaluated on a
 * committed tick interval. Sources are compiled into the pack; packets carry only parameters. */
@org.jetbrains.annotations.ApiStatus.Internal
public record ShaderExpression(String source,double bias,double gain,int phase,int rate) {
    private static final Map<String,MQLEvaluator> FLOAT_PROGRAMS=new ConcurrentHashMap<>();
    public static ShaderExpression constant(double value){return new ShaderExpression(null,value,0,0,0);}
    public static ShaderExpression compile(String source,int phase,int rate) {
        if(!ContinuousPrediction.supportsShader(source))return null;
        return new ShaderExpression(source.trim().toLowerCase(Locale.ROOT),0,1,phase,rate);
    }
    public ShaderExpression add(ShaderExpression b) {
        if(b==null)return null;
        if(b.source==null)return new ShaderExpression(source,bias+b.bias,gain,phase,rate);
        if(source==null)return b.add(this);
        if(!source.equals(b.source) || phase!=b.phase || rate!=b.rate)return null;
        return new ShaderExpression(source,bias+b.bias,gain+b.gain,phase,rate);
    }
    public static void clearCache() {
        FLOAT_PROGRAMS.clear();
        ContinuousPrediction.clearCache();
    }

    public ShaderExpression multiply(double value) {
        if (value == 0.0) return constant(0);
        return new ShaderExpression(source, bias * value, gain * value, phase, rate);
    }

    public ShaderExpression multiply(ShaderExpression b) {
        if (b == null) return null;
        if (b.source == null) return multiply(b.bias);
        if (source == null) return b.multiply(bias);
        return null; // Multiple independent programs remain on the ordinary sampled path.
    }

    public double evaluate(double ticks) {
        if (source == null) return bias;
        var env = new MQLData();
        float time = (phase + rate * (float) ticks) / 20f;
        env.setTime(time);
        env.setLifeTime(time);
        return (float) bias + (float) gain * (float) FLOAT_PROGRAMS.computeIfAbsent(source, Molang::compileFloat).evaluate(env);
    }

    public double bound(int duration) {
        if (duration < 0) throw new IllegalArgumentException("Duration must be nonnegative");
        if (gain == 0.0 || source == null) return Math.abs(bias);
        long endPhase = (long) phase + (long) rate * duration;
        return Math.abs(bias) + Math.abs(gain) * ContinuousPrediction.absoluteBound(source,
                Math.max(Math.abs(phase / 20.0), Math.abs(endPhase / 20.0)));
    }
    public ShaderExpression quantized() {
        if(phase<Short.MIN_VALUE || phase>Short.MAX_VALUE || rate<-1 || rate>1)
            throw new UnsupportedOperationException("Shader expression clock outside protocol");
        return new ShaderExpression(Objects.requireNonNull(source),quantize(bias),quantize(gain),phase,rate);
    }
    private static double quantize(double value) {
        double encoded=Math.rint(value*16384)+1048576;
        if(!Double.isFinite(encoded)||encoded<0||encoded>=2097152)throw new UnsupportedOperationException("Shader expression coefficient outside protocol");
        return (encoded-1048576)/16384;
    }
}
