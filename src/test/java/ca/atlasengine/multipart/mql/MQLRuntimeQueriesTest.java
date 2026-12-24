package ca.atlasengine.multipart.mql;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class MQLRuntimeQueriesTest {
    @Test void sharedCompiledExpressionKeepsEachModelsInputsSeparate() throws Exception {
        var expression = new MQLPoint(JsonParser.parseString("[\"query.head_yaw\",\"q.strength * math.sin(q.anim_time * 180)\",0]").getAsJsonArray());
        assertEquals(30, expression.evaluate(.5,Map.of("head_yaw",30.0,"strength",2.0)).x(), 1e-12);
        assertEquals(2, expression.evaluate(.5,Map.of("head_yaw",30.0,"strength",2.0)).y(), 1e-12);
        assertEquals(-45, expression.evaluate(.5,Map.of("head_yaw",-45.0,"strength",5.0)).x(), 1e-12);
        assertEquals(30, expression.evaluate(.5,Map.of("head_yaw",30.0,"strength",2.0)).x(), 1e-12);
        assertEquals(0,expression.evaluate(.5).x(),1e-12);
    }
}
