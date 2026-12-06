package com.waitye.bbskimodo;

import com.mojang.blaze3d.systems.RenderSystem;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.api.client.editor.FilmEditorTool;
import mchorse.bbs_mod.cubic.data.model.Model;
import mchorse.bbs_mod.film.FilmMatrices;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.TrackKind;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.film.controller.UIFilmController;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlay;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.render.*;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL11;

/** Real film viewport tool; left-click adds or selects, left-drag moves, Escape exits. */
public final class ScenePathTool extends FilmEditorTool {
    private final UIFilmController controller;
    private boolean dragging;
    public ScenePathTool(UIFilmController controller) { this.controller = controller; }
    private ScenePath state() { return KimodoControls.path(controller.panel); }
    private boolean ready(UIContext context) {
        return !state().locked && context != null && !UIOverlay.has(context) && !controller.isPlaying()
            && !controller.isRecording() && !controller.canControl() && !controller.panel.isFlying();
    }
    static Matrix4f capture(UIFilmController controller) {
        Replay replay = controller.panel.replayEditor.getReplay();
        if (replay == null || !(replay.form.get() instanceof ModelForm form)) throw new IllegalArgumentException("Root ModelForm required");
        NewIKCompat.runtime().ensureIdle(controller.panel);
        if (replay.relative.get() || form.anchor.get().hasTarget()) throw new IllegalArgumentException("Path does not support relative or attached actors yet");
        var profile=RigProfiles.resolve(form);
        var ancestors=new java.util.HashSet<String>();
        if(profile==null)ancestors.add("anchor");else {
            var by=new java.util.HashMap<String,RigProfile.Bone>();profile.skeleton().forEach(b->by.put(b.name(),b));
            for(String n=by.get(profile.root()).parent();n!=null;n=by.get(n).parent())ancestors.add(n);
        }
        for (var channel : java.util.List.of(replay.keyframes.x, replay.keyframes.y, replay.keyframes.z, replay.keyframes.yaw, replay.keyframes.bodyYaw))
            if (channel.getKeyframes().size() > 1 || !channel.getLoops().isEmpty()) throw new IllegalArgumentException("Path requires static actor placement tracks");
        for (var entry : replay.properties.tracks.entrySet()) {
            var id = entry.getKey(); var channel = entry.getValue();
            boolean placement = id.kind() == TrackKind.PROPERTY && (id.subject().startsWith("transform") || id.subject().equals("anchor"))
                || id.kind() == TrackKind.BONE && ancestors.contains(id.subject());
            if (placement && (!channel.getKeyframes().isEmpty() || !channel.getLoops().isEmpty()))
                throw new IllegalArgumentException("Path requires static actor placement tracks");
        }
        if(profile!=null) {
            var frame=KimodoSkeletonTool.modelFrame(controller,replay);
            var context=MotionContinuation.sampleTarget(form,replay.properties,new float[]{controller.panel.getCursor(0)}).get(0);
            return customFrame(frame,profile,context);
        }
        Matrix4f anchor = FilmMatrices.getBoneCompositeMatrix(controller.getEntities(), controller.getCurrentEntity(), replay,
            0, 0, 0, controller.panel.getRunner().getTransition(controller.getContext() == null ? 0 : controller.getContext().getTransition()), "pose.bones.anchor", true);
        if (anchor == null) throw new IllegalArgumentException("Cubic Star model required");
        return ScenePath.sourceFrame(anchor);
    }
    /** Include the root bind pivot and static ancestor pose, independent of current root motion. */
    static Matrix4f customFrame(Matrix4f modelFrame,RigProfile profile,java.util.Map<String,MotionClip.Value> context) {
        var pose=new java.util.HashMap<>(context);
        pose.putAll(RigRetarget.forward(profile,KimodoRigEditor.calibrationPose("stand",0),context));
        var origin=RigKinematics.points(profile,pose).get(profile.root());
        var frame=new Matrix4f(modelFrame).translate(origin);
        float scale=profile.backend().equals("cubic")?16:1;
        if(profile.backend().equals("bobj"))frame.rotateY((float)Math.PI);
        float factor=.75F*profile.pixelsPerUnit()/scale;
        return ScenePath.upright(frame.rotateY((float)Math.toRadians(profile.facingDegrees())).scale(-factor,factor,-factor));
    }
    public static void begin(UIFilmController controller, ScenePath path) {
        if (controller.isPlaying() || controller.isRecording() || controller.canControl() || controller.panel.isFlying())
            throw new IllegalArgumentException("Pause scene playback before editing path");
        Matrix4f frame = capture(controller); Replay replay = controller.panel.replayEditor.getReplay();
        path.begin(frame, replay, controller.panel.getCursor());
        path.formData = replay.form.toData(); path.propertiesData = replay.properties.toData(); path.replayData = replay.keyframes.toData();
    }
    public static void validate(UIFilmController controller, ScenePath path) {
        Replay replay = controller.panel.replayEditor.getReplay();
        if (path.frame == null || replay != path.actor || path.tick != controller.panel.getCursor()
            || !path.formData.equals(replay.form.toData()) || !path.propertiesData.equals(replay.properties.toData())
            || !path.replayData.equals(replay.keyframes.toData()) || !path.frame.equals(capture(controller), .002F))
            throw new IllegalArgumentException("Path scene changed; rebuild path at the intended start tick");
    }
    private Vector3f[] ray(UIContext context) {
        var area = controller.panel.preview.getViewport(); var camera = controller.panel.getCamera();
        Vector3f offset = new Vector3f();
        Vector3f direction = camera.getMouseRay(context.mouseX, context.mouseY, area.x, area.y, area.w, area.h, offset);
        return new Vector3f[]{new Vector3f((float) camera.position.x, (float) camera.position.y, (float) camera.position.z).add(offset), direction};
    }
    @Override public boolean click(UIContext context) {
        ScenePath path = state();
        if (!path.enabled || !path.editing || !ready(context) || context.mouseButton != 0
            || !controller.panel.preview.getViewport().isInside(context)) return false;
        try {
            validate(controller, path); Vector3f[] ray = ray(context);
            int chosen = -1; float nearest = Float.POSITIVE_INFINITY;
            for (int i = 0; i < path.points.size(); i++) {
                Vector3f delta = path.world(i).sub(ray[0]); float t = delta.dot(ray[1]);
                float tolerance = Math.max(.10F, Math.min(.6F, t * .012F));
                if (t > 0 && new Vector3f(delta).sub(new Vector3f(ray[1]).mul(t)).length() <= tolerance && t < nearest) { chosen = i; nearest = t; }
            }
            if (chosen >= 0) { path.selected = chosen; dragging = chosen > 0; }
            else {
                Vector3f hit = ScenePath.planeHit(ray[0], ray[1], path.world(0).y);
                if (hit != null) { path.add(hit, KimodoControls.duration(controller.panel)); dragging = true; }
            }
            path.message = "";
        } catch (Exception error) { path.message = KimodoText.error(error.getMessage()); path.editing = false; }
        return true;
    }
    @Override public boolean release(UIContext context) {
        if (context.mouseButton != 0 || !dragging) return false;
        dragging = false; return true;
    }
    @Override public boolean key(UIContext context) {
        ScenePath path = state(); if (!path.editing || !ready(context)) return false;
        if (context.isPressed(GLFW.GLFW_KEY_ESCAPE)) { path.editing = false; dragging = false; return true; }
        if (context.isPressed(GLFW.GLFW_KEY_DELETE) && controller.panel.preview.getViewport().isInside(context)) {
            path.delete(KimodoControls.duration(controller.panel)); return true;
        }
        return false;
    }
    @Override public void updateTool(UIContext context) {
        ScenePath path = state();
        if (!path.editing || !path.enabled || !ready(context)) { dragging = false; return; }
        try {
            validate(controller, path);
            if (dragging && controller.panel.preview.getViewport().isInside(context)) {
                Vector3f[] ray = ray(context); Vector3f hit = ScenePath.planeHit(ray[0], ray[1], path.world(0).y);
                if (hit != null) path.move(hit);
            }
        } catch (Exception error) { dragging = false; path.editing = false; path.message = KimodoText.error(error.getMessage()); }
    }
    @Override public void stopTool() { dragging = false; }
    @Override protected void onRemove(mchorse.bbs_mod.ui.framework.elements.UIElement parent) {
        state().editing = false; dragging = false; super.onRemove(parent);
    }
    @Override public void renderTool(WorldRenderContext context) {
        ScenePath path = state();
        if (!path.enabled || path.frame == null || path.actor != controller.panel.replayEditor.getReplay()) return;
        var camera = context.camera().getPos(); Matrix4f matrix = context.matrixStack().peek().getPositionMatrix();
        BufferBuilder builder = Tessellator.getInstance().getBuffer();
        boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean depthWrite = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        RenderSystem.enableDepthTest(); RenderSystem.depthMask(false);
        try {
        RenderSystem.setShader(GameRenderer::getPositionColorProgram); RenderSystem.disableCull();
        builder.begin(VertexFormat.DrawMode.TRIANGLES, VertexFormats.POSITION_COLOR);
        for (int i = 0; i < path.points.size(); i++) {
            Vector3f p = path.world(i).sub((float) camera.x, (float) camera.y, (float) camera.z); p.y += .025F;
            if (i > 0) {
                Vector3f a = path.world(i - 1).sub((float) camera.x, (float) camera.y, (float) camera.z); a.y += .025F;
                Vector3f side = new Vector3f(p.z - a.z, 0, a.x - p.x);
                if (side.lengthSquared() > 1e-8) { side.normalize(.018F); quad(builder, matrix, new Vector3f(a).add(side), new Vector3f(a).sub(side), new Vector3f(p).sub(side), new Vector3f(p).add(side), false); }
            }
            float s = i == path.selected ? .12F : .085F;
            quad(builder, matrix, new Vector3f(p).add(-s, 0, -s), new Vector3f(p).add(s, 0, -s), new Vector3f(p).add(s, 0, s), new Vector3f(p).add(-s, 0, s), i == path.selected);
            // Vertical marker remains visible when viewed parallel to the route plane.
            quad(builder, matrix, new Vector3f(p).add(-s, 0, 0), new Vector3f(p).add(s, 0, 0), new Vector3f(p).add(s, .2F, 0), new Vector3f(p).add(-s, .2F, 0), i == path.selected);
        }
        BufferRenderer.drawWithGlobalProgram(builder.end());
        } finally {
            RenderSystem.depthMask(depthWrite);
            if (depth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            if (cull) RenderSystem.enableCull(); else RenderSystem.disableCull();
        }
    }
    private static void quad(BufferBuilder b, Matrix4f m, Vector3f a, Vector3f c, Vector3f d, Vector3f e, boolean selected) {
        for (Vector3f p : new Vector3f[]{a, c, d, a, d, e}) b.vertex(m, p.x, p.y, p.z).color(selected ? 1F : .15F, selected ? .65F : .8F, selected ? .1F : 1F, 1F).next();
    }
}
