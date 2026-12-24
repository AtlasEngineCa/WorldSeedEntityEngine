package ca.atlasengine.multipart.mql;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Conservative algebraic periods, in whole server ticks. No observed-value guessing. */
final class ExpressionPeriod {
    private static final Map<String,Integer> CACHE=new ConcurrentHashMap<>();
    private static final Set<String> TIME_QUERIES=Set.of("q.anim_time","query.anim_time","q.time","query.time","q.life_time","query.life_time");
    private static final Set<String> FUNCTIONS=Set.of("math.sin","math.cos","math.abs","math.min","math.max","math.clamp");
    static int ticks(String source){return CACHE.computeIfAbsent(source,ExpressionPeriod::parse);}
    private static int parse(String source) {
        try {var p=new Parser(source.toLowerCase(Locale.ROOT));var result=p.expression();p.space();return p.at==p.s.length()?result.period:0;}
        catch(IllegalArgumentException unsupported){return 0;}
    }
    static int combine(int a,int b) {
        if(a==0 || b==0)return 0;int x=a,y=b;while(y!=0){int r=x%y;x=y;y=r;}
        long lcm=(long)a/x*b;return lcm<=128?(int)lcm:0;
    }
    private record Term(boolean affine,double slope,double intercept,int period) {
        boolean constant(){return affine && slope==0;}
    }
    private static Term affine(double slope,double intercept) {
        if(!Double.isFinite(slope)||!Double.isFinite(intercept)||Math.abs(slope)>7200||Math.abs(intercept)>36000)throw new IllegalArgumentException();
        return new Term(true,slope,intercept,slope==0?1:0);
    }
    private static Term add(Term a,Term b,double sign) {
        if(a.affine && b.affine)return affine(a.slope+sign*b.slope,a.intercept+sign*b.intercept);
        return new Term(false,0,0,combine(a.period,b.period));
    }
    private static Term multiply(Term a,Term b) {
        if(a.constant() && b.affine)return affine(a.intercept*b.slope,a.intercept*b.intercept);
        if(b.constant() && a.affine)return affine(b.intercept*a.slope,b.intercept*a.intercept);
        return new Term(false,0,0,combine(a.period,b.period));
    }
    private static final class Parser {
        final String s;int at;
        Parser(String s){this.s=s;}
        void space(){while(at<s.length() && Character.isWhitespace(s.charAt(at)))at++;}
        boolean take(char c){space();if(at<s.length() && s.charAt(at)==c){at++;return true;}return false;}
        void require(char c){if(!take(c))throw new IllegalArgumentException();}
        Term expression(){var a=product();while(true){if(take('+'))a=add(a,product(),1);else if(take('-'))a=add(a,product(),-1);else return a;}}
        Term product(){var a=atom();while(true){if(take('*'))a=multiply(a,atom());else if(take('/')){var b=atom();if(!b.constant()||b.intercept==0)throw new IllegalArgumentException();a=multiply(a,affine(0,1/b.intercept));}else return a;}}
        Term atom() {
            if(take('+'))return atom();if(take('-'))return multiply(affine(0,-1),atom());
            if(take('(')){var a=expression();require(')');return a;}
            space();int start=at;
            if(at<s.length() && (Character.isDigit(s.charAt(at))||s.charAt(at)=='.')) {
                while(at<s.length() && (Character.isDigit(s.charAt(at))||s.charAt(at)=='.'))at++;
                return affine(0,Double.parseDouble(s.substring(start,at)));
            }
            while(at<s.length() && (Character.isLetterOrDigit(s.charAt(at))||s.charAt(at)=='.'||s.charAt(at)=='_'))at++;
            String name=s.substring(start,at);
            if(TIME_QUERIES.contains(name))return affine(1,0);
            if(!FUNCTIONS.contains(name))throw new IllegalArgumentException();
            require('(');var a=expression();int period=a.period;
            int arguments=name.equals("math.clamp")?3:name.equals("math.min")||name.equals("math.max")?2:1;
            for(int i=1;i<arguments;i++){require(',');period=combine(period,expression().period);}
            require(')');
            if(name.equals("math.sin")||name.equals("math.cos")) {
                if(a.affine) {
                    if(a.slope==0)return affine(0,name.equals("math.sin")?Math.sin(Math.toRadians(a.intercept)):Math.cos(Math.toRadians(a.intercept)));
                    double ticks=7200/Math.abs(a.slope);
                    // Restrict affine coefficients/offsets to a modest numerical range;
                    // large cancellation can destroy periodic equivalence in double math.
                    if(ticks!=Math.rint(ticks)||ticks<1||ticks>128||Math.abs(a.intercept)>36000)return new Term(false,0,0,0);
                    period=(int)ticks;
                }
            }
            return new Term(false,0,0,period);
        }
    }
}
