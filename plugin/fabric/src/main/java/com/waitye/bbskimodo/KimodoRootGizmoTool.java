package com.waitye.bbskimodo;

import com.mojang.blaze3d.systems.RenderSystem;
import mchorse.bbs_mod.api.client.editor.FilmEditorTool;
import mchorse.bbs_mod.film.FilmTarget;
import mchorse.bbs_mod.film.FilmMatrices;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.film.controller.UIFilmController;
import mchorse.bbs_mod.ui.framework.UIContext;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlay;
import mchorse.bbs_mod.ui.utils.Gizmo;
import mchorse.bbs_mod.ui.utils.GizmoDrag;
import mchorse.bbs_mod.ui.framework.elements.input.UIPropTransform;
import mchorse.bbs_mod.ui.film.replays.UIReplayPropTransform;
import mchorse.bbs_mod.utils.Axis;
import mchorse.bbs_mod.utils.pose.Transform;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.GameRenderer;
import net.minecraft.client.render.Tessellator;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.opengl.GL11;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Viewport editor for the independent horizontal root key at the film cursor.
 *
 * <p>The existing timeline dialog remains available for exact numeric edits.  This tool adds
 * a small X/Z gizmo in the film viewport and changes only the selected independent root key, preserving
 * its Y, rotation, interpolation and style data.  It is deliberately opt-in from the Kimodo
 * panel so ordinary BBS viewport clicks keep their normal behaviour.</p>
 */
public final class KimodoRootGizmoTool extends FilmEditorTool {
    private static final Map<UIFilmController, java.lang.ref.WeakReference<HorizontalRootTransform>> TRANSFORMS = new WeakHashMap<>();
    private final UIFilmController controller;
    private final HorizontalRootTransform transform;
    private Replay replay;
    private Matrix4f basis;
    private static boolean registered;
    private static final Map<UIFilmController, Replay> SELECTED = new WeakHashMap<>();
    private static final Gizmo.HandleMask MASK = Gizmo.HandleMask.of(
        java.util.EnumSet.of(Gizmo.Op.MOVE, Gizmo.Op.SCREEN), java.util.EnumSet.noneOf(Axis.class));

    public KimodoRootGizmoTool(UIFilmController controller) {
        this.controller = controller;
        this.transform = (HorizontalRootTransform) transformFor(controller);
        this.add(this.transform);
    }

    public static void select(UIFilmController controller, Replay replay) {
        if (controller != null) SELECTED.put(controller, replay);
    }

    public static void clear(UIFilmController controller) {
        if (controller != null) SELECTED.remove(controller);
    }

    @Override public void stopTool() {
        // BBS calls this on EVERY mouse release, including the click selecting a root key.
        // Selection and placement must survive it so the next click can start a gesture.
    }

    @Override public FilmTarget target(FilmTarget original) {
        Replay selected = controller.panel.replayEditor.getReplay();
        if (KimodoSettings.rootGizmo.get() && SELECTED.get(controller) == selected
            && selected != null && KimodoRootNodes.key(selected,controller.panel.getCursor(0F)) != null)
            return FilmTarget.root(mchorse.bbs_mod.ui.framework.elements.input.drag.TransformSpace.GLOBAL);
        return null;
    }

    public static void register() {
        if (registered) return;
        registered = true;
        mchorse.bbs_mod.api.client.events.FilmGizmoEvents.DRAW.register((context, stencil, stack) -> {
            for (UIFilmController controller : TRANSFORMS.keySet().toArray(UIFilmController[]::new)) {
                if (controller.getEntities() != context.entities || controller.panel.replayEditor.getReplay() != context.replay
                    || !ownsRoot(controller)) continue;
                HorizontalRootTransform transform = (HorizontalRootTransform) transformFor(controller);
                transform.sync();
                if (transform.getTransform() == null) return true;
                Vector3f point = transform.getTransform().translate;
                var camera = context.camera.getPos();
                stack.push();
                try {
                    stack.translate(point.x-camera.x,point.y-camera.y,point.z-camera.z);
                    Gizmo.INSTANCE.reorientForSpace(stack, context.gizmoTarget.space(), context.gizmoView,
                        FilmMatrices.getReplayWorldAxes(context.entity, context.transition));
                    if (stencil == null) Gizmo.INSTANCE.captureVisual(stack,MASK);
                    else Gizmo.INSTANCE.renderStencil(stack,MASK);
                } finally { stack.pop(); }
                return true;
            }
            return false;
        });
    }

    /** Shared with the BBS gizmo placement mixin so draw, stencil and drag use one target. */
    public static UIPropTransform transformFor(UIFilmController controller) {
        synchronized (TRANSFORMS) {
            var reference = TRANSFORMS.get(controller);
            var transform = reference == null ? null : reference.get();
            if (transform == null) {
                transform = new HorizontalRootTransform(controller);
                TRANSFORMS.put(controller, new java.lang.ref.WeakReference<>(transform));
            }
            return transform;
        }
    }

    public static boolean ownsRoot(UIFilmController controller) {
        if (controller == null || !KimodoSettings.rootGizmo.get()) return false;
        Replay replay = controller.panel.replayEditor.getReplay();
        return replay instanceof KimodoReplayAccess
            && SELECTED.get(controller) == replay
            && controller.getEditTarget().is(FilmTarget.Kind.ROOT)
            && KimodoRootNodes.key(replay, controller.panel.getCursor(0F)) != null;
    }

    @Override
    public Boolean startGizmo(UIContext context, int stencilIndex) {
        if (!ready(context) || !ownsRoot(controller)) return null;
        HorizontalRootTransform transform = (HorizontalRootTransform) transformFor(controller);
        transform.sync();
        if (transform.getTransform() == null) return null;
        GizmoDrag drag = GizmoDrag.fromRenderedGizmo(controller.panel.getCamera(),controller.panel.preview.getViewport());
        if (drag == null) return false;
        drag.setGlobalAxes(FilmMatrices.getReplayWorldAxes(controller.getCurrentEntity(),
            controller.panel.getRunner().getTransition(0)));
        drag.setFrameAxes(new Matrix4f(),new Matrix4f());
        return Gizmo.INSTANCE.start(stencilIndex, context.mouseX, context.mouseY, transform, drag);
    }

    private boolean ready(UIContext context) {
        return context != null && !UIOverlay.has(context) && KimodoSettings.rootGizmo.get()
            && !controller.isPlaying() && !controller.isRecording() && !controller.canControl()
            && !controller.panel.isFlying() && controller.panel.preview.getViewport().isInside(context);
    }

    private Replay selectedReplay() {
        Replay value = controller.panel.replayEditor.getReplay();
        if (value == null || !(value.form.get() instanceof ModelForm form)) return null;
        if (!form.boneTracks.get()) return null;
        return value;
    }

    @Override
    public void renderTool(WorldRenderContext context) {
        if (!KimodoSettings.rootTrajectory.get() && !KimodoSettings.constraintView.get()) return;
        Replay selected = selectedReplay();
        if (selected == null || !(selected instanceof KimodoReplayAccess)) return;
        replay = selected;
        try { basis = KimodoRootNodes.basis(controller, selected); }
        catch (RuntimeException error) { return; }
        var camera = context.camera().getPos();
        Matrix4f matrix = context.matrixStack().peek().getPositionMatrix();
        boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean depthWrite = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        try {
            RenderSystem.setShader(GameRenderer::getPositionColorProgram);
            RenderSystem.disableCull();
            BufferBuilder builder = Tessellator.getInstance().getBuffer();
            builder.begin(VertexFormat.DrawMode.DEBUG_LINES, VertexFormats.POSITION_COLOR);
            drawTrajectory(builder, matrix, camera);
            BufferRenderer.drawWithGlobalProgram(builder.end());
        } finally {
            RenderSystem.depthMask(depthWrite);
            if (depth) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            if (cull) RenderSystem.enableCull(); else RenderSystem.disableCull();
        }
    }

    private void drawTrajectory(BufferBuilder builder, Matrix4f matrix, net.minecraft.util.math.Vec3d camera) {
        if (replay == null || basis == null) return;
        var view = KimodoControls.constraintView(replay);
        boolean highlight = view != null && view.roots();
        if (!highlight && !KimodoSettings.rootTrajectory.get()) return;
        var channel = ((KimodoReplayAccess) replay).kimodo$root();
        var keys = channel.getKeyframes();
        if (keys.isEmpty()) return;
        float first = keys.get(0).getTick();
        float last = keys.get(keys.size() - 1).getTick();
        Vector3f previous = null;
        int steps = Math.max(1, Math.min(4096, (int)Math.ceil(last-first)));
        for (int i=0; i<=steps; i++) {
            float tick = i==steps ? last : first+(last-first)*i/steps;
            var sample = KimodoRootNodes.sample(replay, tick);
            if (sample == null) continue;
            Vector3f point = KimodoRootNodes.world(basis, sample.translate.x, sample.translate.z)
                .sub((float) camera.x, (float) camera.y, (float) camera.z);
            if (previous != null) {
                if (highlight && view.contains(tick)) line(builder,matrix,previous,point,.34F,.67F,1F);
                else if (KimodoSettings.rootTrajectory.get()) line(builder, matrix, previous, point, .95F, .75F, .15F);
            }
            previous = point;
        }
        for (var frame : keys) {
            var point = KimodoRootNodes.world(basis, frame.getValue().translate.x, frame.getValue().translate.z)
                .sub((float) camera.x, (float) camera.y, (float) camera.z);
            boolean active = highlight && view.contains(frame.getTick());
            if (!active && !KimodoSettings.rootTrajectory.get()) continue;
            float s = .045F;
            line(builder, matrix, new Vector3f(point).add(-s, 0, 0), new Vector3f(point).add(s, 0, 0), active?.34F:1F, active?.67F:.8F, active?1F:.1F);
            line(builder, matrix, new Vector3f(point).add(0, 0, -s), new Vector3f(point).add(0, 0, s), active?.34F:1F, active?.67F:.8F, active?1F:.1F);
        }
    }

    private static void line(BufferBuilder builder, Matrix4f matrix, Vector3f a, Vector3f b,
                             float red, float green, float blue) {
        builder.vertex(matrix, a.x, a.y, a.z).color(red, green, blue, 1F).next();
        builder.vertex(matrix, b.x, b.y, b.z).color(red, green, blue, 1F).next();
    }

    /** Native gizmo adapter whose translation writes the independent horizontal root channel. */
    public interface HorizontalRootSync { void kimodo$sync(); }

    private static final class HorizontalRootTransform extends UIReplayPropTransform implements HorizontalRootSync {
        private final UIFilmController controller;
        private Replay replay;
        private float tick;
        private Matrix4f basis;

        private HorizontalRootTransform(UIFilmController controller) {
            this.controller = controller;
            this.callbacks(this::preRoot, this::postRoot, this::endRoot);
            this.noScale();
        }

        private void preRoot() {
            if (replay != null) replayAccess().kimodo$root().preNotify();
        }
        private void postRoot() {
            if (replay != null) replayAccess().kimodo$root().postNotify();
        }
        private void endRoot() {
            if (replay != null) replayAccess().kimodo$root().preNotify(mchorse.bbs_mod.settings.values.IValueListener.FLAG_UNMERGEABLE);
        }
        private KimodoReplayAccess replayAccess() { return (KimodoReplayAccess) replay; }

        @Override public void kimodo$sync() { sync(); }
        private void sync() {
            if (isEditing()) return;
            Replay value = controller.panel.replayEditor.getReplay();
            float cursor = controller.panel.getCursor(0F);
            var key = value == null ? null : KimodoRootNodes.key(value, cursor);
            if (!(value instanceof KimodoReplayAccess) || key == null) {
                replay = null; basis = null; setTransform(null); return;
            }
            try {
                basis = KimodoRootNodes.basis(controller, value);
                Vector3f world = KimodoRootNodes.world(basis, key.getValue().translate.x, key.getValue().translate.z);
                Transform transform = new Transform();
                transform.rotationMode = Transform.RotationMode.EULER;
                transform.translate.set(world);
                transform.rotate.zero();
                transform.scale.set(1F, 1F, 1F);
                replay = value; tick = cursor; setTransform(transform);
            } catch (RuntimeException error) {
                replay = null; basis = null; setTransform(null);
            }
        }

        @Override public boolean isRotationChannelOnly() { return false; }
        @Override public void setT(Axis axis, double x, double y, double z) {
            if (replay == null || basis == null) return;
            Vector3f local;
            try { local = KimodoRootNodes.local(basis, x, z); }
            catch (IllegalArgumentException error) { return; }
            var key = KimodoRootNodes.key(replay,tick);
            if (key == null || !Float.isFinite(local.x) || !Float.isFinite(local.z)
                || Math.abs(local.x)>4096 || Math.abs(local.z)>4096) return;
            var next = (mchorse.bbs_mod.utils.pose.PoseTransform)key.getValue().copy();
            next.translate.x=local.x; next.translate.z=local.z;
            if (next.translate.equals(key.getValue().translate)) return;
            preCallback();
            key.setValue(next);
            if (getTransform() != null) getTransform().translate.set(KimodoRootNodes.world(basis,local.x,local.z));
            postCallback();
        }
        @Override public void setS(Axis axis, double x, double y, double z) {}
        @Override public void setR(Axis axis, double x, double y, double z) {}
    }
}
