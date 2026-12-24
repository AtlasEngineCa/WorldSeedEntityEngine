package ca.atlasengine.multipart.mql;

import com.google.gson.JsonArray;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContinuousPredictionTest {
    @Test void admitsContinuousTimeSubsetWithoutClaimingExternalOrDiscontinuousInputs() throws Exception {
        for(String source:new String[]{"query.anim_time*20","3*math.sin(query.anim_time*360+20)",
                "math.sin(q.anim_time*180)+2*math.cos(q.anim_time*360)","query.anim_time*query.anim_time/2+3",
                "query.anim_time*math.sin(query.anim_time*360)",
                "math.sin(query.anim_time*720)*math.cos(query.anim_time*180)",
                "(1+query.anim_time*query.anim_time)*math.sin(query.anim_time*360)",
                // Phase modulation stays smooth while the inner sinusoid's peak rate is bounded.
                "math.sin(math.sin(query.anim_time))",
                "9+math.cos((q.anim_time*90*2-60)+math.sin(q.anim_time*90*2)*20)*3"}) {
            assertTrue(ContinuousPrediction.supports(source),source);
            var array=new JsonArray();array.add(source);array.add(0);array.add(0);
            assertTrue(new MQLPoint(array).supportsContinuousPrediction());
        }
        for(String source:new String[]{"query.anim_time>.1?20:0","math.floor(query.anim_time)",
                "math.random(0,1)","query.speed*2","1/query.anim_time","math.sin(query.anim_time*100000)",
                // Nested sinusoids whose phase can move faster than 10 Hz, or by an unknown amount.
                "math.sin(math.sin(query.anim_time*3000)*200)",
                "math.sin(query.anim_time*math.sin(query.anim_time*90))",
                "math.sin(query.anim_time*2000)*math.cos(query.anim_time*2000)",
                "math.sin(query.anim_time*2000)*math.sin(query.anim_time*1000)*math.cos(query.anim_time*1000)",
                "math.sin(query.anim_time)/math.cos(query.anim_time)",
                "math.sin(query.anim_time)*query.anim_time*query.anim_time*query.anim_time*query.anim_time",
                "query.anim_time*query.anim_time*query.anim_time*query.anim_time"}) {
            assertFalse(ContinuousPrediction.supports(source),source);
            var array=new JsonArray();array.add(0);array.add(source);array.add(0);
            assertFalse(new MQLPoint(array).supportsContinuousPrediction());
        }
    }
}
