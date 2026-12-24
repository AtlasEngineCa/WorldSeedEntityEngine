package ca.atlasengine.multipart.mql;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ExpressionPeriodTest {
    @Test void onlyAlgebraicallyPeriodicBoundedSourcesReuseWholeTickPhases() {
        assertEquals(10,ExpressionPeriod.ticks("4*(math.sin(q.anim_time*90*4*2+150)+1)"));
        assertEquals(20,ExpressionPeriod.ticks("math.max(math.sin(q.time*720),math.cos(q.time*360))"));
        assertEquals(40,ExpressionPeriod.ticks("math.clamp(math.sin(q.time*180),-1,1)"));
        assertEquals(10,ExpressionPeriod.ticks("math.sin(math.cos(q.time*720)*90)"));
        assertEquals(1,ExpressionPeriod.ticks("5"));
        for(String source:new String[]{"q.time","q.time+math.sin(q.time*720)","math.sin(q.time*q.time)",
                "math.random(0,1)","q.head_yaw","math.sin(q.time*345600)","math.sin((q.time*720+100000000000000000000)-100000000000000000000)"})
            assertEquals(0,ExpressionPeriod.ticks(source),source);
    }
    @Test void provenPeriodsMatchOriginalDoubleEvaluationAcrossTheFullProceduralClock() {
        for(String source:new String[]{"4*(math.sin(q.anim_time*90*4*2+150)+1)","math.max(math.sin(q.time*720),math.cos(q.time*360))","math.sin(math.cos(q.time*720)*90)"}) {
            int period=ExpressionPeriod.ticks(source);var expression=Molang.compile(source);
            for(double tick:new double[]{-32768,-19763.375,-1.25,0,14401.0625,32767.875}) {
                var original=new MQLData();original.setTime(tick/20);original.setLifeTime(tick/20);
                double wrapped=tick-Math.floor(tick/period)*period;var normalized=new MQLData();normalized.setTime(wrapped/20);normalized.setLifeTime(wrapped/20);
                assertEquals(expression.evaluate(original),expression.evaluate(normalized),1e-9,source+" tick="+tick);
            }
        }
    }
}
