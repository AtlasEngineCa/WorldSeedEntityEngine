package ca.atlasengine.multipart.animationpack;

import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.RenderMode;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.performance.TestFixtures;
import ca.atlasengine.multipart.performance.TestPack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Curves that outlive the server. Plays from {@link TestPack}. */
class CurveFileTest {
    private static final String GOLEM=TestPack.GOLEM;
    @TempDir Path directory;
    private static Path pack() throws Exception {return TestPack.inline();}
    private Path path(){return CurveFile.beside(directory.resolve("pack"));}

    /** The bytes the client would get for every curve of a golem that walks and attacks, and how many curves that took measuring. */
    private record Run(List<String> curves,long measured) {}
    /** Everything is loaded afresh, as after a restart. */
    private Run run(CurveFile file,Path assets) throws Exception {
        var before=CurveFile.current;
        MinecraftServer.init();
        try {
            TestFixtures.loadModels(assets,"model_mappings.json");CurveFile.current=file;
            var definition=definition();
            var model=new TestFixtures.Model(GOLEM);model.setRenderMode(RenderMode.CPU);
            model.init(TestFixtures.loadedInstance(),new Pos(0,1,0),1);
            var handler=new AnimationHandlerImpl(model,false);handler.playRepeat("walk");
            var predictor=new RuntimePosePredictor(model,handler,definition.bones().stream().map(RuntimePoseWindow.Bone::name).toList());
            var curves=new ArrayList<String>();long measured=RuntimePoseWindow.MEASURED.sum();
            for(int tick=0;tick<120;tick++) {
                if(tick%50==20)handler.playOnce("attack",5,null);
                if(tick==75)handler.stopOnce(4);
                var ahead=predictor.fitAhead(definition,RuntimePoseWindow.MAX_TICKS,false);
                curves.add(tick+" ahead "+bytes(ahead,definition));
                var next=predictor.fitPreferred(definition);
                curves.add(tick+" next "+bytes(next.window(),definition)+" "+next.error());
                handler.renderAnimations().forEach(animation->animation.tick());model.draw();
            }
            handler.destroy();model.destroy();
            return new Run(curves,RuntimePoseWindow.MEASURED.sum()-measured);
        } finally {CurveFile.current=before;MinecraftServer.stopCleanly();}
    }
    private static String bytes(RuntimePoseWindow window,RuntimePoseDefinition definition) {
        return window==null?"none":window.duration()+" "+window.clockStepBand()+" "+window.modelRadiusBound()+" "+HexFormat.of().formatHex(window.encode(definition.palette()).bytes());
    }
    private static RuntimePoseDefinition definition() throws Exception {
        try(var files=Files.walk(pack().resolve("models"))) {
            for(var manifest:files.filter(file->file.endsWith("runtime_manifest.json")).toList()) {
                var definition=RuntimePoseDefinition.load(manifest);if(definition.modelId().equals(GOLEM))return definition;
            }
        }
        throw new AssertionError("No golem in the pack");
    }
    private CurveFile reopened() {
        var file=new CurveFile(path());file.load();return file;
    }

    @Test void aCurveReadFromTheFileIsTheOneWorkedOutLive() throws Exception {
        var live=run(null,pack().resolve("assets"));assertTrue(live.measured()>0);
        var first=reopened();assertEquals(0,first.size());
        assertEquals(live.curves(),run(first,pack().resolve("assets")).curves(),"Keeping curves changes none");
        first.save();
        var second=reopened();assertEquals(first.size(),second.size());assertTrue(second.size()>50,second.size()+" curves");
        var again=run(second,pack().resolve("assets"));
        assertEquals(live.curves(),again.curves());assertEquals(0,again.measured(),"Every curve was in the file");
        System.out.println("Curve file: "+live.curves().size()+" curves compared, "+new HashSet<>(live.curves().stream().map(line->line.replaceFirst("\\d+ ","")).toList()).size()
                +" of them different, "+live.measured()+" measured live; "+second.size()+" stored in "+Files.size(path())+" bytes");
    }
    @Test void aChangedClipThrowsItsCurvesAway() throws Exception {
        reopenedWith(pack().resolve("assets"));
        // The attack turns one arm a little further; the walk stays as it was.
        var assets=directory.resolve("assets");
        try(var files=Files.walk(pack().resolve("assets").toRealPath())) {
            var root=pack().resolve("assets").toRealPath();
            for(var file:files.filter(f->f.equals(root.resolve("model_mappings.json")) || f.startsWith(root.resolve("models").resolve(GOLEM))).filter(Files::isRegularFile).toList()) {
                var copy=assets.resolve(root.relativize(file));Files.createDirectories(copy.getParent());Files.copy(file,copy);
            }
        }
        turnFurther(assets);
        var live=run(null,assets);var file=reopened();var again=run(file,assets);
        assertEquals(live.curves(),again.curves(),"No curve of the old clip is used");
        assertNotEquals(live.curves(),run(null,pack().resolve("assets")).curves(),"The clip did change");
        assertTrue(again.measured()>0 && again.measured()<live.measured(),"The attack was fitted again, the walk was not: "+again.measured()+" of "+live.measured());
    }
    private CurveFile reopenedWith(Path assets) throws Exception {
        var file=reopened();run(file,assets);file.save();return file;
    }
    private static void turnFurther(Path assets) throws Exception {
        try(var files=Files.walk(assets.resolve("models").resolve(GOLEM))) {
            for(var file:files.filter(f->f.toString().endsWith(".json")).toList()) {
                var json=com.google.gson.JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                if(!json.has("animations") || !json.get("animations").isJsonObject() || !json.getAsJsonObject("animations").has("attack"))continue;
                for(var bone:json.getAsJsonObject("animations").getAsJsonObject("attack").getAsJsonObject("bones").entrySet())
                    for(var key:bone.getValue().getAsJsonObject().getAsJsonObject("rotation").entrySet()) {
                        var value=key.getValue().getAsJsonObject().getAsJsonArray("post").get(0).getAsJsonObject();
                        if(!value.get("x").getAsJsonPrimitive().isNumber() || value.get("x").getAsDouble()==0)continue;
                        value.addProperty("x",value.get("x").getAsDouble()+4);Files.writeString(file,json.toString());return;
                    }
            }
        }
        throw new AssertionError("No keyframe to change");
    }
    @Test void aDamagedFileIsNotUsed() throws Exception {
        reopenedWith(pack().resolve("assets"));
        var path=path();byte[] whole=Files.readAllBytes(path);
        assertFalse(Files.exists(path().resolveSibling(path().getFileName()+".part")));
        for(int at:new int[]{0,20,100,whole.length/2,whole.length-1}) {
            byte[] flipped=whole.clone();flipped[at]^=4;Files.write(path,flipped);assertEquals(0,reopened().size(),"One bit wrong at "+at);
        }
        for(int length:new int[]{0,30,whole.length/2,whole.length-1}){Files.write(path,Arrays.copyOf(whole,length));assertEquals(0,reopened().size(),"Cut off at "+length);}
        Files.write(path,whole);assertTrue(reopened().size()>50);
    }
    /** One line in the log, once, and no other sign of it: what was in the file stays, and so does what is in memory. */
    @Test void aPlaceThatCannotBeWrittenOnlyLosesTheCurves() throws Exception {
        var none=new CurveFile.Curve(null,null,null);
        var kept=reopened();kept.put(new CurveFile.Key(1,2),none);kept.save();byte[] before=Files.readAllBytes(path());
        var part=path().resolveSibling(path().getFileName()+".part");
        var lines=new ArrayList<String>();var log=java.util.logging.Logger.getLogger(CurveFile.class.getName());
        var listener=new java.util.logging.Handler() {
            @Override public void publish(java.util.logging.LogRecord record){if(record.getLevel()==java.util.logging.Level.WARNING)lines.add(record.getMessage()+(record.getThrown()==null?"":" and a stack trace"));}
            @Override public void flush(){} @Override public void close(){}
        };
        log.addHandler(listener);
        try {
            // A full disk.
            if(Files.exists(Path.of("/dev/full"))) {
                Files.createSymbolicLink(part,Path.of("/dev/full"));
                saveTwice(reopened(),none);assertFalse(Files.exists(part,LinkOption.NOFOLLOW_LINKS));
                assertEquals(1,lines.size(),lines.toString());
            }
            // A folder that is read-only, where the user running this respects that, and one that is not there.
            lines.clear();
            if(directory.toFile().setWritable(false) && !Files.isWritable(directory)) {
                saveTwice(reopened(),none);assertEquals(1,lines.size(),lines.toString());
            }
            directory.toFile().setWritable(true);lines.clear();
            saveTwice(new CurveFile(CurveFile.beside(directory.resolve("missing/pack"))),none);
            assertEquals(1,lines.size(),lines.toString());assertFalse(lines.getFirst().contains("stack trace") || lines.getFirst().contains("\n"),lines.toString());
        } finally {directory.toFile().setWritable(true);log.removeHandler(listener);}
        assertArrayEquals(before,Files.readAllBytes(path()));assertEquals(1,reopened().size());
    }
    private static void saveTwice(CurveFile file,CurveFile.Curve curve) {
        int size=file.size();file.put(new CurveFile.Key(3,4),curve);file.save();file.put(new CurveFile.Key(5,6),curve);file.save();
        assertEquals(size+1,file.size(),"Nothing piles up for a file that cannot be written");
    }
    @Test void aCurveThatHadNoTimeIsNotKept() throws Exception {
        var full=reopened();run(full,pack().resolve("assets"));
        long budget=ca.atlasengine.multipart.GpuSettings.getFitBudgetMicros();
        var hurried=new CurveFile(directory.resolve("hurried"));
        try {
            // Knots may use half of the budget, which is gone after the first curve of a tick; a tick never ends here.
            ca.atlasengine.multipart.GpuSettings.setFitBudgetMicros(1_000_000_000);
            RuntimePosePredictor.beginTickBudget(this,1);RuntimePosePredictor.spendFit(600_000_000_000L);
            run(hurried,pack().resolve("assets"));
        } finally {ca.atlasengine.multipart.GpuSettings.setFitBudgetMicros(budget);}
        assertTrue(hurried.size()<full.size(),"Curves without knots were left out: "+hurried.size()+" of "+full.size());
    }
    /** Curves made while the knots were shut off are in the caches; they must not stay there for good. */
    @Test void curvesMadeWhileKnotsWereShutOffAreFittedAgain() throws Exception {
        long budget=ca.atlasengine.multipart.GpuSettings.getFitBudgetMicros();var before=CurveFile.current;
        MinecraftServer.init();
        try {
            TestFixtures.loadModels(pack().resolve("assets"),"model_mappings.json");CurveFile.current=new CurveFile(path());
            var model=new TestFixtures.Model(GOLEM);model.setRenderMode(RenderMode.CPU);
            model.init(TestFixtures.loadedInstance(),new Pos(0,1,0),1);
            var handler=new AnimationHandlerImpl(model,false);handler.playRepeat("walk");
            var definition=definition();var fresh=definition(); // Curves are shared per definition, so another one has none yet.
            var names=definition.bones().stream().map(RuntimePoseWindow.Bone::name).toList();
            var predictor=new RuntimePosePredictor(model,handler,names);var reference=new RuntimePosePredictor(model,handler,names);
            int without=0;
            for(int tick=0;tick<40;tick++) {
                ca.atlasengine.multipart.GpuSettings.setFitBudgetMicros(0);
                var best=bytes(reference.fitAhead(fresh,RuntimePoseWindow.MAX_TICKS,false),fresh);
                ca.atlasengine.multipart.GpuSettings.setFitBudgetMicros(1_000_000_000);
                var slow=new RuntimePosePredictor.KnotCost(0);for(int fit=0;fit<3;fit++){slow.begin(System.nanoTime());slow.end(50_000_000);}
                RuntimePosePredictor.knotCost(GOLEM,slow);
                var shutOff=bytes(predictor.fitAhead(definition,RuntimePoseWindow.MAX_TICKS,false),definition);
                assertEquals(shutOff,bytes(predictor.fitAhead(definition,RuntimePoseWindow.MAX_TICKS,false),definition),"Kept while they are shut off");
                if(!shutOff.equals(best))without++;
                var quick=new RuntimePosePredictor.KnotCost(0);quick.end(1);RuntimePosePredictor.knotCost(GOLEM,quick);
                assertTrue(RuntimePosePredictor.knotFitPossible(definition));
                // Without a budget, or this fit has ten milliseconds, which a cold machine may not keep to.
                ca.atlasengine.multipart.GpuSettings.setFitBudgetMicros(0);
                assertEquals(best,bytes(predictor.fitAhead(definition,RuntimePoseWindow.MAX_TICKS,false),definition),"Tick "+tick);
                handler.renderAnimations().forEach(animation->animation.tick());model.draw();
            }
            assertTrue(without>0,"Knots matter for this clip");
            var contents=CurveFile.contents();
            assertTrue(contents.getFirst().startsWith(GOLEM+": ") && contents.getFirst().contains("; MISSING: walk lacks some"),contents.toString());
            System.out.println("Shut off and tried again: "+without+" of 40 curves were worse without knots; "+contents);
            handler.destroy();model.destroy();
        } finally {ca.atlasengine.multipart.GpuSettings.setFitBudgetMicros(budget);CurveFile.current=before;MinecraftServer.stopCleanly();}
    }
}
