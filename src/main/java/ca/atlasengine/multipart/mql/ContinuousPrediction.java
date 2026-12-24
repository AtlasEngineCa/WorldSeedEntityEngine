package ca.atlasengine.multipart.mql;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Conservative whitelist for deterministic, continuous time expressions. It admits cubic
 * polynomials, bounded-frequency affine-phase sinusoids, and their bounded products. It does not evaluate
 * gameplay queries, branches, random functions, or infer continuity from dense samples. */
final class ContinuousPrediction {
    /** Triangle bound over the admitted grammar, including between temporal probes. */
    static double absoluteBound(String source, double time) {
        if (source == null) return 0;
        return new Bound(source.toLowerCase(Locale.ROOT), time).expression();
    }

    static boolean supportsShader(String source) {
        return SHADER_SUPPORT.computeIfAbsent(source, ContinuousPrediction::checkShader);
    }

    static void clearCache() {
        SHADER_SUPPORT.clear();
    }

    private static final int MAX_DEPTH = 128;
    private static final Map<String, Boolean> SHADER_SUPPORT = new ConcurrentHashMap<>();
    private static final Set<String> TIME_QUERIES = Set.of("q.anim_time", "query.anim_time", "q.time", "query.time", "q.life_time", "query.life_time");

    private static boolean checkShader(String source) {
        if (source.length() > 4096) return false;
        try {
            var parser = new Bound(source.toLowerCase(Locale.ROOT), 1);
            double bound = parser.expression();
            parser.space();
            return parser.at == parser.s.length() && Double.isFinite(bound);
        } catch (RuntimeException unsupported) {
            return false;
        }
    }

    private static final class Bound {
        final String s;
        final double time;
        int at;
        int depth;

        Bound(String s, double time) { this.s = s; this.time = time; }
        void space() { while (at < s.length() && Character.isWhitespace(s.charAt(at))) at++; }
        boolean take(char c) { space(); if (at < s.length() && s.charAt(at) == c) { at++; return true; } return false; }

        double expression() {
            if (++depth > MAX_DEPTH) throw new IllegalArgumentException();
            try {
                double v = product();
                while (true) {
                    if (take('+') || take('-')) v += product();
                    else return v;
                }
            } finally {
                depth--;
            }
        }

        double product() {
            double v = atom();
            while (true) {
                if (take('*')) v *= atom();
                else if (take('/')) {
                    // Denominators are constant under supports(); evaluate their actual value.
                    int start = at;
                    double denomBound = atom();
                    if (!Double.isFinite(denomBound)) return Double.POSITIVE_INFINITY;
                    String denominator = s.substring(start, at);
                    if (denominator.contains("q.") || denominator.contains("query.")) throw new IllegalArgumentException();
                    try {
                        double d = Math.abs(Molang.compile(denominator).evaluate(new MQLData()));
                        if (d == 0 || !Double.isFinite(d)) return Double.POSITIVE_INFINITY;
                        v /= d;
                    } catch (Exception invalid) {
                        return Double.POSITIVE_INFINITY;
                    }
                } else return v;
            }
        }

        double atom() {
            if (++depth > MAX_DEPTH) throw new IllegalArgumentException();
            try {
                if (take('+') || take('-')) return atom();
                if (take('(')) { double v = expression(); if (!take(')')) throw new IllegalArgumentException(); return v; }
                space();
                int start = at;
                if (at < s.length() && (Character.isDigit(s.charAt(at)) || s.charAt(at) == '.')) {
                    while (at < s.length() && (Character.isDigit(s.charAt(at)) || s.charAt(at) == '.')) at++;
                    if (at < s.length() && (s.charAt(at) == 'e' || s.charAt(at) == 'E')) {
                        int expStart = at++;
                        if (at < s.length() && (s.charAt(at) == '+' || s.charAt(at) == '-')) at++;
                        int digitsStart = at;
                        while (at < s.length() && Character.isDigit(s.charAt(at))) at++;
                        if (at == digitsStart) at = expStart;
                    }
                    return Math.abs(Double.parseDouble(s.substring(start, at)));
                }
                while (at < s.length() && (Character.isLetterOrDigit(s.charAt(at)) || s.charAt(at) == '.' || s.charAt(at) == '_')) at++;
                String name = s.substring(start, at);
                if (TIME_QUERIES.contains(name)) return time;
                if (name.equals("math.sin") || name.equals("math.cos")) {
                    if (!take('(')) throw new IllegalArgumentException();
                    double argBound = expression();
                    if (!take(')')) throw new IllegalArgumentException();
                    return Double.isFinite(argBound) ? 1 : Double.POSITIVE_INFINITY;
                }
                if (name.equals("math.abs")) {
                    if (!take('(')) throw new IllegalArgumentException();
                    double value = expression();
                    if (!take(')')) throw new IllegalArgumentException();
                    return value;
                }
                if (name.equals("math.min") || name.equals("math.max") || name.equals("math.clamp")) {
                    if (!take('(')) throw new IllegalArgumentException();
                    double a = expression();
                    if (!take(',')) throw new IllegalArgumentException();
                    double b = expression();
                    if (name.equals("math.clamp")) {
                        if (!take(',')) throw new IllegalArgumentException();
                        double c = expression();
                        if (!take(')')) throw new IllegalArgumentException();
                        if (!Double.isFinite(a) || !Double.isFinite(b) || !Double.isFinite(c)) return Double.POSITIVE_INFINITY;
                        return Math.max(b, c);
                    }
                    if (!take(')')) throw new IllegalArgumentException();
                    return Math.max(a, b);
                }
                throw new IllegalArgumentException();
            } finally {
                depth--;
            }
        }
    }
    /** {@code amplitude} bounds the harmonic part; infinite when a product makes it unknown. */
    private record Term(double[] polynomial, boolean harmonic, double frequency, int degree, double amplitude) {
        boolean constant() {return !harmonic && polynomial[1]==0 && polynomial[2]==0 && polynomial[3]==0;}
    }
    static boolean supports(String source) {
        try {var parser=new Parser(source.toLowerCase(Locale.ROOT));parser.expression();parser.space();return parser.at==parser.source.length();}
        catch(IllegalArgumentException unsupported){return false;}
    }
    private static final class Parser {
        final String source;int at;
        Parser(String source){this.source=source;}
        void space(){while(at<source.length() && Character.isWhitespace(source.charAt(at)))at++;}
        boolean take(char c){space();if(at<source.length() && source.charAt(at)==c){at++;return true;}return false;}
        void require(char c){if(!take(c))throw new IllegalArgumentException();}
        Term expression(){
            Term value=product();
            while(true){if(take('+'))value=add(value,product(),1);else if(take('-'))value=add(value,product(),-1);else return value;}
        }
        Term product(){
            Term value=atom();
            while(true){
                if(take('*'))value=multiply(value,atom());
                else if(take('/')){var denominator=atom();if(!denominator.constant() || denominator.polynomial[0]==0)throw new IllegalArgumentException();value=multiply(value,constant(1/denominator.polynomial[0]));}
                else return value;
            }
        }
        Term atom(){
            if(take('+'))return atom();if(take('-'))return multiply(constant(-1),atom());
            if(take('(')){var value=expression();require(')');return value;}
            space();int start=at;
            if(at<source.length() && (Character.isDigit(source.charAt(at)) || source.charAt(at)=='.')) {
                while(at<source.length() && (Character.isDigit(source.charAt(at)) || source.charAt(at)=='.'))at++;
                try{return constant(Double.parseDouble(source.substring(start,at)));}catch(NumberFormatException invalid){throw new IllegalArgumentException();}
            }
            while(at<source.length() && (Character.isLetterOrDigit(source.charAt(at)) || source.charAt(at)=='.' || source.charAt(at)=='_'))at++;
            String name=source.substring(start,at);
            if(name.equals("query.anim_time") || name.equals("q.anim_time") || name.equals("query.time") || name.equals("q.time")
                    || name.equals("query.life_time") || name.equals("q.life_time"))return new Term(new double[]{0,1,0,0},false,0,1,0);
            if(name.equals("math.sin") || name.equals("math.cos")) {
                require('(');Term argument=expression();require(')');
                if(argument.polynomial[2]!=0 || argument.polynomial[3]!=0)throw new IllegalArgumentException();
                // A sinusoid inside the phase (phase modulation) is still smooth: its phase moves at
                // most as fast as the affine part plus the inner sinusoid's peak rate, in degrees.
                double rate=Math.abs(argument.polynomial[1])+(argument.harmonic?argument.amplitude*Math.toRadians(argument.frequency):0);
                if(!(rate<=3600))throw new IllegalArgumentException();
                return new Term(new double[4],true,rate,0,1);
            }
            throw new IllegalArgumentException();
        }
    }
    private static Term constant(double value){if(!Double.isFinite(value))throw new IllegalArgumentException();return new Term(new double[]{value,0,0,0},false,0,0,0);}
    private static Term add(Term a,Term b,double sign){
        double[] p=new double[4];for(int i=0;i<4;i++){p[i]=a.polynomial[i]+sign*b.polynomial[i];if(!Double.isFinite(p[i]))throw new IllegalArgumentException();}
        return new Term(p,a.harmonic||b.harmonic,Math.max(a.frequency,b.frequency),Math.max(a.degree,b.degree),a.amplitude+b.amplitude);
    }
    private static Term multiply(Term a,Term b){
        // Products add spectral bandwidth (sin(a)*cos(b) contains a+b), not
        // merely the largest input frequency. Keep the same 10 Hz ceiling and
        // cubic envelope as the original subset. Runtime spatial fitting still
        // decides whether an admitted expression can use a one-tick GPU window.
        double frequency=a.frequency+b.frequency;int degree=a.degree+b.degree;
        if(frequency>3600 || degree>3)throw new IllegalArgumentException();
        double[] p=new double[4];for(int i=0;i<4;i++)for(int j=0;j<4;j++) {
            double value=a.polynomial[i]*b.polynomial[j];if(!Double.isFinite(value) || i+j>3 && value!=0)throw new IllegalArgumentException();
            if(i+j<4)p[i+j]+=value;
        }
        for(double value:p)if(!Double.isFinite(value))throw new IllegalArgumentException();
        double amplitude=a.constant()?Math.abs(a.polynomial[0])*b.amplitude:b.constant()?Math.abs(b.polynomial[0])*a.amplitude
                :a.harmonic||b.harmonic?Double.POSITIVE_INFINITY:0;
        return new Term(p,a.harmonic||b.harmonic,frequency,degree,amplitude);
    }
}
