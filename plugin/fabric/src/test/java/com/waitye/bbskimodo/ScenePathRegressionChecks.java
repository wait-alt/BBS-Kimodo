package com.waitye.bbskimodo;

import java.util.List;
import mchorse.bbs_mod.cubic.data.model.Model;
import mchorse.bbs_mod.cubic.data.model.ModelGroup;
import mchorse.bbs_mod.cubic.render.CubicMatrixRenderer;
import mchorse.bbs_mod.cubic.render.CubicRenderer;
import net.minecraft.client.util.math.MatrixStack;
import org.joml.Matrix4f;
import org.joml.Vector3f;

public final class ScenePathRegressionChecks {
    private static int checks;
    private static void check(boolean pass) {
        checks++; if (!pass) throw new AssertionError("Scene path check " + checks);
    }
    private static void near(Vector3f a, Vector3f b) { check(a.distance(b) < 2e-5F); }
    private static void rejects(Runnable operation) {
        try { operation.run(); throw new AssertionError("Invalid path accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    /** Actual BBS cubic renderer matrix walk, including bone capture and ModelForm half-turn. */
    private static Matrix4f captured(Model model, ModelGroup group, Matrix4f outer) {
        var capture = new CubicMatrixRenderer(model);
        CubicRenderer.processRenderModel(capture, null, new MatrixStack(), model);
        return new Matrix4f(outer).rotateY((float)Math.PI).mul(capture.matrices.get(group.index))
            .translate(group.initial.translate.x / 16, group.initial.translate.y / 16, group.initial.translate.z / 16)
            .rotateY((float)Math.PI);
    }
    public static void run() {
        Model model = new Model(null);
        ModelGroup anchor = new ModelGroup("anchor"), move = new ModelGroup("Move_X");
        anchor.initial.translate.set(0, 16, 0); move.initial.translate.set(0, 16, 0);
        anchor.children.add(move); model.topGroups.add(anchor); model.initialize();
        for (float yaw : new float[]{0, 45, 90, 179, -90}) {
            for (Vector3f scale : List.of(new Vector3f(1), new Vector3f(2, 1.5F, .6F))) {
                anchor.reset(); move.reset();
                anchor.current.rotate.y = 23; anchor.current.scale.set(1.2F, .8F, .9F);
                anchor.current.translate.add(3, 4, -2);
                Matrix4f outer = new Matrix4f().translation(10, 64, -7).rotateY((float)Math.toRadians(yaw)).scale(scale);
                Matrix4f frame = ScenePath.sourceFrame(captured(model, anchor, outer));
                Vector3f before = captured(model, move, outer).transformPosition(new Vector3f());
                // Converter uses 12 pixels per SOMA meter and translation-channel axes [-1,1,1].
                move.current.translate.add(12 * 1.4F, 0, -12 * 2.3F);
                Vector3f after = captured(model, move, outer).transformPosition(new Vector3f());
                Vector3f predicted = frame.transformDirection(new Vector3f(1.4F, 0, 2.3F));
                near(after.sub(before), predicted);
                var path = new ScenePath(); path.begin(frame, new Object(), 20);
                Vector3f world = frame.transformPosition(new Vector3f(1.4F, 0, 2.3F));
                path.add(world, 4); near(path.world(1), world);
                check(Math.abs(path.points.get(1).x() - 1.4) < 1e-5);
                check(Math.abs(path.points.get(1).z() - 2.3) < 1e-5);
            }
        }
        rejects(() -> ScenePath.sourceFrame(new Matrix4f().scale(0)));
        rejects(() -> ScenePath.sourceFrame(new Matrix4f().rotateX(.1F)));
        rejects(() -> ScenePath.sourceFrame(new Matrix4f().scale(1, -1, 1)));
        check(ScenePath.planeHit(new Vector3f(0, 2, 0), new Vector3f(1, 0, 0), 0) == null);
        check(ScenePath.planeHit(new Vector3f(0, 2, 0), new Vector3f(0, 1, 0), 0) == null);
        check(ScenePath.planeHit(new Vector3f(0, 600, 0), new Vector3f(0, -1, 0), 0) == null);
        near(ScenePath.planeHit(new Vector3f(3, 2, -5), new Vector3f(0, -1, 0), 0), new Vector3f(3, 0, -5));
        var path = new ScenePath(); path.begin(new Matrix4f().translation(10, 64, -7), new Object(), 10);
        path.add(new Vector3f(10, 64, -5), 4); path.add(new Vector3f(12, 64, -5), 4);
        check(path.points.get(1).time() == 2 && path.points.get(2).time() == 4);
        path.selected = 1; path.time(1.5, 4); check(path.points.get(1).time() == 1.5);
        path.time(0, 4); check(path.points.get(1).time() == 1.5);
        var frozen = path.request(4);
        check(!frozen.json(4).has("initial_heading_degrees"));
        path.move(new Vector3f(11, 64, -4)); check(frozen.waypoints().get(1).x() == 0);
        path.selected = 0; path.move(new Vector3f(20, 64, 0)); path.delete(4);
        check(path.points.get(0).equals(new ScenePath.Point(0, 0, 0)) && path.points.size() == 3);
        path.selected = 1; path.delete(4); check(path.points.size() == 2 && path.points.get(1).time() == 4);
        path.rescale(4, 8); check(path.points.get(1).time() == 8);
        path.headingEnabled = true; path.heading = 90; path.dense = true;
        check(path.request(8).json(8).get("initial_heading_degrees").getAsInt() == 90);
        rejects(() -> new ScenePath.Request(List.of(new ScenePath.Point(0, 0, 0)), false, null).json(4));
        rejects(() -> new ScenePath.Request(List.of(new ScenePath.Point(0, 0, 0), new ScenePath.Point(.001, 1, 0)), false, null).json(4));
        check(new ScenePath.Request(List.of(new ScenePath.Point(0, 0, 0), new ScenePath.Point(3, 1, 0)), true, null).json(4).getAsJsonArray("waypoints").size() == 2);
        path.selected = 1; path.time(3, 8); check(path.points.get(1).time() == 3);
        path.time(9, 8); path.time(Double.NaN, 8); path.time(.001, 8); check(path.points.get(1).time() == 3);
        check(path.request(8).json(8).getAsJsonArray("waypoints").get(1).getAsJsonObject().get("time").getAsInt() == 3);
        rejects(() -> new ScenePath.Request(List.of(new ScenePath.Point(0, 0, 0), new ScenePath.Point(4, 1, 0)), false, Double.NaN).json(4));
        path.reset(); check(path.frame == null && path.points.isEmpty() && !path.editing);
        System.out.println("BBS_KIMODO_SCENE_PATH_OK " + checks);
    }
}
