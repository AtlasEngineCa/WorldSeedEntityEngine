package ca.atlasengine.multipart.mql;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ShaderExpressionTest {
    @Test void boundsContainCompiledContinuousFunctionsAcrossTheirInterval() {
        var sources=List.of("4*(math.sin(q.anim_time*720+150)+1)","math.clamp(math.sin(q.time*360)*40,-50,5)",
                "math.sin(q.time*90+math.sin(q.time*180)*20)","math.min(q.time*3,math.cos(q.time))", "+math.abs(q.time-20)/(2-1)","q.time*q.time*q.time");
        for(String source:sources)for(int phase:new int[]{-32760,-31,0,912,32760}) {
            var expression=ShaderExpression.compile(source,phase,1);assertNotNull(expression,source);
            for(int i=0;i<=100;i++)assertTrue(Math.abs(expression.evaluate(i/100.))<=expression.bound(1)*(1+1e-5)+1e-5,source);
        }
        for(String source:List.of("q.head_yaw","math.random(0,1)","q.time>1?2:0","1/q.time","math.floor(q.time)","math.sin(q.time) trailing"))
            assertNull(ShaderExpression.compile(source,0,1),source);
    }
    @Test void affineCompositionKeepsIndependentProgramsSeparate() {
        var a=ShaderExpression.compile("math.sin(q.time*360)",10,-1);
        var sum=a.multiply(2).add(ShaderExpression.constant(3)).add(a.multiply(4));
        assertEquals(3+6*a.evaluate(.3),sum.evaluate(.3),1e-6);
        assertNull(a.add(ShaderExpression.compile("math.cos(q.time*360)",10,-1)));
        assertNull(a.multiply(a));
        assertThrows(UnsupportedOperationException.class,()->a.multiply(100).quantized());
    }
}
