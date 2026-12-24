package ca.atlasengine.multipart.performance;

import org.junit.jupiter.api.Test;

import java.nio.file.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A client whose packets stop for a while, and one whose server does. Set PROBE_GAPS to a part of the scenes' names, or
 * to "all", to write what every scene shows in gaps of 0.2 to 5 seconds to build/gap-playback.txt.
 */
class GapPlaybackTest {
    private static GapPlayback.Report play(String scene,GapPlayback.Kind kind,int length) throws Exception {
        return GapPlayback.play(GapPlayback.scenes().stream().filter(s->s.name().startsWith(scene)).findFirst().orElseThrow(),kind,length,10);
    }
    /** Its root is only known a few ticks ahead, and without a root the shader draws nothing. */
    @Test void aModelThatChangesSizeStaysVisible() throws Exception {
        var report=play("ticktick grows",GapPlayback.Kind.NETWORK,20);
        assertEquals(0,report.hiddenFrames,report.toString());
    }
    @Test void report() throws Exception {
        String only=System.getenv("PROBE_GAPS");
        org.junit.jupiter.api.Assumptions.assumeTrue(only!=null);
        var text=new StringBuilder();
        for(var scene:GapPlayback.loops())if(only.equals("all") || scene.name().contains(only))
            add(text,"LOOPS",scene,20,GapPlayback.Kind.NETWORK);
        for(var kind:GapPlayback.Kind.values())for(var scene:GapPlayback.scenes())if(only.equals("all") || scene.name().contains(only))
            for(int length:new int[]{4,10,20,40,100})add(text,kind.name(),scene,length,kind);
    }
    private static void add(StringBuilder text,String title,GapPlayback.Scene scene,int length,GapPlayback.Kind kind) throws Exception {
        text.append(String.format("%-8s %-34s %3d t  %s%n",title,scene.name(),length,GapPlayback.play(scene,kind,length,10)));
        Files.writeString(Path.of("build/gap-playback.txt"),text);
    }
}
