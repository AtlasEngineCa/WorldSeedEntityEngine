package ca.atlasengine.multipart.mql;

import com.google.gson.JsonParser;
import ca.atlasengine.multipart.GenericModelImpl;
import ca.atlasengine.multipart.animationpack.RuntimePosePredictor;
import ca.atlasengine.multipart.animations.AnimationHandlerImpl;
import ca.atlasengine.multipart.animations.BoneAnimation;
import ca.atlasengine.multipart.model_bones.ModelBone;
import ca.atlasengine.multipart.model_bones.ModelBoneImpl;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Player;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MolangParityTest {

    private static double eval(String expr, MQLData env) {
        return MQLPoint.compileExpression(expr).evaluate(env);
    }

    private static double eval(String expr) {
        return eval(expr, new MQLData());
    }

    @Test
    void variablesTempsStatementsAndReturn() {
        Map<String, Double> base = Map.of("power", 3.0);
        MQLData env = new MQLData();
        env.setVariables(base);

        assertEquals(15.0, eval("t.a = 2; t.b = v.power + t.a; return t.b * 3; t.b = 999;", env), 1e-9);
        assertEquals(7.0, eval("variable.x = 4; temp.y = 3; variable.x + temp.y;", env), 1e-9);
        // Assignments inside an evaluation must not mutate the read-only base map
        MQLData fresh = new MQLData();
        fresh.setVariables(base);
        assertEquals(0.0, eval("v.x", fresh), 1e-9);
    }

    @Test
    void nullCoalescingRespectsDefinedZeroVsUndefined() {
        MQLData env = new MQLData();
        env.setVariables(Map.of("zero", 0.0, "val", 9.0));
        env.setQueries(Map.of("qzero", 0.0));

        assertEquals(42.0, eval("v.missing ?? 42", env), 1e-9);
        assertEquals(0.0, eval("v.zero ?? 42", env), 1e-9, "defined 0 must NOT fall through ??");
        assertEquals(9.0, eval("v.missing ?? v.val ?? 99", env), 1e-9);
        assertEquals(0.0, eval("q.qzero ?? 12", env), 1e-9);
        assertEquals(12.0, eval("q.missing_q ?? 12", env), 1e-9);
        assertEquals(5.0, eval("t.unset ?? 5", env), 1e-9);
        assertEquals(0.0, eval("t.setzero = 0; t.setzero ?? 5", env), 1e-9);
    }

    @Test
    void loopAccumulationBreakContinueAndSafetyCap() {
        assertEquals(10.0, eval("t.sum = 0; t.i = 1; loop(4, { t.sum = t.sum + t.i; t.i = t.i + 1; }); return t.sum;"), 1e-9);
        // break exits early
        assertEquals(6.0, eval("t.sum = 0; t.i = 1; loop(10, { t.i > 3 ? break; t.sum = t.sum + t.i; t.i = t.i + 1; }); return t.sum;"), 1e-9);
        // continue skips body remainder: 1 + 2 + 4 + 5 = 12
        assertEquals(12.0, eval("t.sum = 0; t.i = 0; loop(5, { t.i = t.i + 1; t.i == 3 ? continue; t.sum = t.sum + t.i; }); return t.sum;"), 1e-9);
        // Safety cap prevents unbounded loops (caps at 1024)
        assertEquals(1024.0, eval("t.c = 0; loop(999999, { t.c = t.c + 1; }); return t.c;"), 1e-9);
    }

    @Test
    void tanLerpRotateAndHermiteBlend() {
        assertEquals(1.0, eval("math.tan(45)"), 1e-9);
        // Shortest-arc rotation across 360/0 wrap
        assertEquals(360.0, eval("math.lerprotate(350, 10, 0.5)"), 1e-9);
        assertEquals(0.0, eval("math.lerprotate(10, 350, 0.5)"), 1e-9);
        assertEquals(45.0, eval("math.lerprotate(0, 90, 0.5)"), 1e-9);
        // Hermite smoothstep 3t^2 - 2t^3
        assertEquals(0.0, eval("math.hermite_blend(0)"), 1e-9);
        assertEquals(0.5, eval("math.hermite_blend(0.5)"), 1e-9);
        assertEquals(1.0, eval("math.hermite_blend(1)"), 1e-9);
        assertEquals(0.15625, eval("math.hermite_blend(0.25)"), 1e-9);
    }

    @Test
    void allThirtyEasingFunctionsEvaluateAccurately() {
        String[] families = {
                "quad", "cubic", "quart", "quint", "sine",
                "expo", "circ", "bounce", "back", "elastic"
        };
        String[] modes = {"in", "out", "in_out"};

        int count = 0;
        for (String family : families) {
            for (String mode : modes) {
                String fn = "math.ease_" + mode + "_" + family;
                count++;
                assertEquals(10.0, eval(fn + "(10, 20, 0)"), 1e-6, fn + " at t=0");
                assertEquals(20.0, eval(fn + "(10, 20, 1)"), 1e-6, fn + " at t=1");
                double mid = eval(fn + "(10, 20, 0.5)");
                assertTrue(Double.isFinite(mid), fn + " at t=0.5 must be finite");
                if (mode.equals("in_out")) {
                    assertEquals(15.0, mid, 1e-6, fn + " symmetric midpoint");
                }
            }
        }
        assertEquals(30, count);

        // Spot-check exact analytic curves
        assertEquals(12.5, eval("math.ease_in_quad(10, 20, 0.5)"), 1e-9);
        assertEquals(17.5, eval("math.ease_out_quad(10, 20, 0.5)"), 1e-9);
        assertEquals(11.25, eval("math.ease_in_cubic(10, 20, 0.5)"), 1e-9);
        assertEquals(18.75, eval("math.ease_out_cubic(10, 20, 0.5)"), 1e-9);
        assertEquals(10.0 + 10.0 * Math.sin(Math.PI / 4.0), eval("math.ease_out_sine(10, 20, 0.5)"), 1e-9);
        assertTrue(eval("math.ease_in_back(0, 1, 0.2)") < 0.0, "ease_in_back anticipates below start");
        assertTrue(eval("math.ease_out_back(0, 1, 0.8)") > 1.0, "ease_out_back overshoots above end");
    }

    @Test
    void modelMolangVariablesDriveLiveCpuAndGpuPoseEvaluation() {
        var server = net.minestom.server.MinecraftServer.init();
        var model = new TestModel();
        var handler = new TestHandler(model);
        try {
            handler.registerAnimation("charge", JsonParser.parseString("""
                    {
                      "loop": true,
                      "animation_length": 1.0,
                      "bones": {
                        "arm": {
                          "rotation": {
                            "0.0": ["v.charge * 90", 0, 0],
                            "1.0": ["v.charge * 90", 0, 0]
                          }
                        }
                      }
                    }
                    """), 0);
            handler.playRepeat("charge");

            var predictor = new RuntimePosePredictor(model, handler, List.of("arm"));

            model.setMolangVariable("v.charge", 0.5);
            assertEquals(0.5, model.getMolangVariable("charge"), 1e-9);
            assertEquals(0.5, model.getMolangVariable("variable.CHARGE"), 1e-9);

            // Runtime RotationMul is (-1, -1, 1), so +45 in animation JSON -> -45 on bone X
            assertEquals(-45.0, model.arm.getPropagatedRotation().x(), 1e-9);
            assertEquals(-45.0, predictor.sample(0).local("arm").rotation().x(), 1e-9);

            // Updating variable invalidates cached transforms immediately without needing a tick
            model.setMolangVariable("charge", 1.0);
            assertEquals(-90.0, model.arm.getPropagatedRotation().x(), 1e-9);
            assertEquals(-90.0, predictor.sample(0).local("arm").rotation().x(), 1e-9);
        } finally {
            handler.destroy();
            model.destroy();
            net.minestom.server.MinecraftServer.stopCleanly();
        }
    }

    private static final class TestBone extends ModelBoneImpl {
        TestBone(String name, GenericModelImpl model) {
            super(Vec.ZERO, name, Vec.ZERO, model, 1f);
        }
        @Override public void draw() {}
        @Override public void setState(String state) {}
        @Override public void addViewer(Player p) {}
        @Override public void removeViewer(Player p) {}
        @Override public void removeGlowing() {}
        @Override public void setGlowing(net.kyori.adventure.util.RGBLike c) {}
        @Override public void removeGlowing(Player p) {}
        @Override public void setGlowing(Player p, net.kyori.adventure.util.RGBLike c) {}
        @Override public void attachModel(ca.atlasengine.multipart.GenericModel m) {}
        @Override public List<ca.atlasengine.multipart.GenericModel> getAttachedModels() { return List.of(); }
        @Override public void detachModel(ca.atlasengine.multipart.GenericModel m) {}
        @Override public void setGlobalRotation(double y, double p) {}
        @Override public Point getPosition() { return Pos.ZERO; }
        @Override public Pos calculatePosition() { return Pos.ZERO; }
        @Override public Point calculateRotation() { return getPropagatedRotation(); }
        @Override public Point calculateScale() { return getPropagatedScale(); }
    }

    private static final class TestModel extends GenericModelImpl {
        final TestBone arm;
        TestModel() {
            setPosition(Pos.ZERO);
            arm = new TestBone("arm", this);
            parts.put("arm", arm);
        }
        @Override public String getId() { return "molang-parity-test"; }
        @Override protected void registerBoneSuppliers() {}
        @Override public Point getDiff(String boneName) { return null; }
        @Override public Point getOffset(String boneName) { return null; }
    }

    private static final class TestHandler extends AnimationHandlerImpl {
        TestHandler(GenericModelImpl model) { super(model); }
        @Override protected void loadDefaultAnimations() {}
    }
}
