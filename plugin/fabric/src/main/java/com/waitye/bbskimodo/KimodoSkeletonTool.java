package com.waitye.bbskimodo;

import java.util.*;
import org.joml.*;
import com.mojang.blaze3d.systems.RenderSystem;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.api.client.editor.FilmEditorTool;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.Replays;
import mchorse.bbs_mod.forms.entities.IEntity;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.film.controller.UIFilmController;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.render.*;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;

/** Line skeletons only; ghost sampling uses detached forms and never poses a shared model. */
final class KimodoSkeletonTool extends FilmEditorTool {
    private final UIFilmController controller;
    private final KimodoGhostCache ghosts = new KimodoGhostCache();
    private Object cachedModel;
    private String cachedModelId;
    private RigProfile cachedProfile;
    private Map<String, String> parents;
    KimodoSkeletonTool(UIFilmController controller) {this.controller=controller;}
    @Override public void stopTool() {
        ghosts.clear();
        cachedModel = null;
        cachedModelId = null;
        cachedProfile = null;
        parents = null;
    }
    static List<Float> ghostTicks(mchorse.bbs_mod.film.replays.Replay replay) {
        return KimodoTimelineOverlay.mappedKeyTimes(replay).stream().map(Double::floatValue).toList();
    }
    private List<KimodoGhostLayout.Sample> updateGhosts(Replay replay, KimodoConstraints.View constraints) {
        var film = controller.panel.getData();
        int before = KimodoSettings.skeletonGhostBeforeCount.get();
        int after = KimodoSettings.skeletonGhostAfterCount.get();
        boolean authored = constraints != null && constraints.poses() && !constraints.strips().isEmpty();
        if (film == null || !authored && (!KimodoSettings.skeleton.get() || !KimodoSettings.skeletonGhosts.get() || before + after == 0)) {
            ghosts.clear();
            return List.of();
        }
        var handler = controller.panel.getUndoHandler();
        var undo = handler == null ? null : handler.getUndoManager().getCurrentUndo();
        if (authored) {
            var strips = constraints.strips();
            return ghosts.update(film.replays,replay,undo,controller.panel.getCursor(0F),before,after,true,constraints.roots(),
                strips.get(0).startTick(),strips.get(strips.size()-1).endTick());
        }
        return ghosts.update(film.replays, replay, undo, controller.panel.getCursor(0F), before, after);
    }

    @Override public void renderTool(WorldRenderContext context) {
        if (!KimodoSettings.skeleton.get() && !KimodoSettings.constraintView.get()) {
            stopTool();
            return;
        }
        if (controller.panel.isFlying()) return;
        var replay = controller.panel.replayEditor.getReplay();
        if (replay == null || !(replay.form.get() instanceof ModelForm form)) {
            stopTool();
            return;
        }
        String modelId = form.model.get();
        var instance = BBSModClient.getModels().getModel(modelId);
        if (instance == null || instance.model == null) return;
        try {
            // Resolving a profile inspects the entire rig. Revalidate on model or profile replacement.
            if (cachedModel != instance.model || !modelId.equals(cachedModelId)
                    || cachedProfile != RigProfiles.configured(form)) {
                var profile = RigProfiles.resolve(form);
                parents = RigKinematics.displayParents(profile);
                cachedProfile = profile;
                cachedModel = instance.model;
                cachedModelId = modelId;
                ghosts.clear();
            }
            var constraints = KimodoControls.constraintView(replay);
            if (constraints == null && !KimodoSettings.skeleton.get()) return;
            var samples = updateGhosts(replay,constraints);
            var currentFrozen = constraints == null ? Set.<String>of() : constraints.frozen(controller.panel.getCursor(0F));
            boolean drawCurrent = KimodoSettings.skeleton.get() || !currentFrozen.isEmpty();
            if (!drawCurrent && samples.isEmpty()) return;
            var current = drawCurrent ? points(controller, replay, parents.keySet()) : null;
            var camera=context.camera().getPos();
            var view=new Matrix4f(context.matrixStack().peek().getPositionMatrix()).translate(-(float)camera.x,-(float)camera.y,-(float)camera.z);
            boolean depth=GL11.glIsEnabled(GL11.GL_DEPTH_TEST),write=GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK),cull=GL11.glIsEnabled(GL11.GL_CULL_FACE),blend=GL11.glIsEnabled(GL11.GL_BLEND);
            int blendSourceRgb=GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB),blendDestinationRgb=GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
            int blendSourceAlpha=GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA),blendDestinationAlpha=GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
            RenderSystem.disableDepthTest();RenderSystem.depthMask(false);RenderSystem.disableCull();RenderSystem.enableBlend();RenderSystem.defaultBlendFunc();
            try {
                RenderSystem.setShader(GameRenderer::getPositionColorProgram);
                var builder=Tessellator.getInstance().getBuffer();builder.begin(VertexFormat.DrawMode.QUADS,VertexFormats.POSITION_COLOR);
                int[] viewport=new int[4];GL11.glGetIntegerv(GL11.GL_VIEWPORT,viewport);
                var stroke=new KimodoSkeletonStroke(builder,RenderSystem.getProjectionMatrix(),RenderSystem.getModelViewMatrix(),viewport[2],viewport[3]);
                int beforeColor = KimodoSettings.skeletonGhostBeforeColor.get();
                int afterColor = KimodoSettings.skeletonGhostAfterColor.get();
                for (var sample : samples) {
                    var points = ghosts.points(sample.tick());
                    if (points == null) continue;
                    int color = sample.side() == KimodoGhostLayout.Side.BEFORE ? beforeColor : afterColor;
                    if (constraints != null && constraints.poses() && !constraints.strips().isEmpty()) {
                        color = sample.tick() == controller.panel.getCursor(0F) ? KimodoConstraints.POSE : 0xb850e49b;
                    }
                    var frozen = constraints == null ? Set.<String>of() : constraints.frozen(sample.tick());
                    drawPoints(stroke,view,points,parents,color,KimodoGhostLayout.opacity(color,sample.depth()),frozen);
                }
                if (drawCurrent) drawPoints(stroke,view,current,parents,0xff33fff2,1F,currentFrozen);
                BufferRenderer.drawWithGlobalProgram(builder.end());
            } finally {
                RenderSystem.depthMask(write);
                com.mojang.blaze3d.platform.GlStateManager._blendFuncSeparate(
                    blendSourceRgb,blendDestinationRgb,blendSourceAlpha,blendDestinationAlpha);
                if(depth)RenderSystem.enableDepthTest();else RenderSystem.disableDepthTest();
                if(cull)RenderSystem.enableCull();else RenderSystem.disableCull();
                if(blend)RenderSystem.enableBlend();else RenderSystem.disableBlend();
            }
        } catch(RuntimeException ignored) { /* Unsupported models must not disable the editor. */ }
    }
    /** FilmMatrices asks for anchor targets by ID, including both ends of an animated anchor.
     * Evaluate only actors it actually reads. Each sample owns all its forms and entities. */
    private static final class GhostEntities extends HashMap<String, IEntity> {
        private final Replays replays;
        private final float tick;

        private final String authoredId;
        private final boolean includeRoot;
        GhostEntities(Replays replays, float tick, String authoredId, boolean includeRoot) {
            this.includeRoot = includeRoot;
            this.authoredId = authoredId;
            this.replays = replays;
            this.tick = tick;
        }

        @Override public IEntity get(Object key) {
            if (!(key instanceof String id) || id.isEmpty()) return null;
            var entity = super.get(id);
            if (entity != null) return entity;
            var replay = replays.getById(id);
            if (replay == null) return null;
            var form = mchorse.bbs_mod.forms.FormUtils.copy(replay.form.get());
            if (form == null) return null;
            entity = new mchorse.bbs_mod.forms.entities.StubEntity(net.minecraft.client.MinecraftClient.getInstance().world);
            entity.setForm(form);
            replay.keyframes.apply(tick, entity);
            replay.properties.apply(mchorse.bbs_mod.film.replays.tracks.TrackContext.frame(form, 0, null), tick, 1);
            if (form instanceof ModelForm model) {
                var pose = id.equals(authoredId) ? null : KimodoMainPreview.sample(replay, tick);
                var root = pose == null && (includeRoot || !id.equals(authoredId)) ? KimodoRootNodes.sample(replay, tick) : null;
                if (pose != null || root != null) {
                    var merged = model.pose.get().copy();
                    if (pose != null) {
                        merged.transforms.putAll(pose.transforms);
                    } else {
                        var transform = merged.getOrCreate(RigProfiles.rootName(model));
                        transform.translate.x = root.translate.x;
                        transform.translate.z = root.translate.z;
                    }
                    model.pose.setRuntimeValue(merged);
                }
            }
            put(id, entity);
            return entity;
        }
    }

    static Map<String,Vector3f> ghostPoints(Replays replays, String selectedId, float tick) {
        return ghostPoints(replays,selectedId,tick,false,true);
    }

    static Map<String,Vector3f> ghostPoints(Replays replays, String selectedId, float tick, boolean authored, boolean includeRoot) {
        var entities = new GhostEntities(replays, tick, authored ? selectedId : null, includeRoot);
        var selected = replays.getById(selectedId);
        if (selected == null) return Map.of();
        var entity = entities.get(selectedId);
        if (entity == null || !(entity.getForm() instanceof ModelForm form)) return Map.of();
        var context=mchorse.bbs_mod.film.FilmControllerContext.instance;
        var oldEntities=context.entities;var oldEntity=context.entity;var oldReplay=context.replay;
        try {
            context.entities=entities;context.entity=entity;context.replay=selected;
            var placement=mchorse.bbs_mod.film.FilmMatrices.getAnchorMatrix(entities,entity,selected,0,0,0,1,form.anchor.get());
            var renderer=mchorse.bbs_mod.forms.FormUtilsClient.getRenderer(form);
            if(placement==null || renderer==null)return Map.of();
            if(renderer instanceof mchorse.bbs_mod.forms.renderers.ModelFormRenderer modelRenderer)modelRenderer.ensureAnimator(1);
            var matrices=renderer.collectMatrices(entity,1);var result=new HashMap<String,Vector3f>();
            for(String bone:RigKinematics.displayParents(RigProfiles.configured(form)).keySet()) {
                var cache=matrices.get(bone);if(cache==null || cache.origin()==null)continue;
                var point=placement.transformPosition(cache.origin().getTranslation(new Vector3f()));
                if(point.isFinite())result.put(bone,point);
            }
            return Map.copyOf(result);
        } finally {context.entities=oldEntities;context.entity=oldEntity;context.replay=oldReplay;}
    }
    /** Copy evaluated pivot positions, never the shared ModelGroup.current left by another actor. */
    static Map<String,Vector3f> points(UIFilmController controller, Replay replay) {
        return points(controller, replay, null);
    }
    private static Map<String,Vector3f> points(UIFilmController controller, Replay replay, Set<String> bones) {
        return KimodoRootNodes.withActor(controller,replay,() -> {
            var entity=controller.getEntities().get(replay.getId());
            if(entity==null || !(entity.getForm() instanceof ModelForm form)) return Map.of();
            float transition=controller.panel.getRunner().getTransition(0);
            var placement=mchorse.bbs_mod.film.FilmMatrices.getAnchorMatrix(controller.getEntities(),entity,replay,
                0,0,0,transition,form.anchor.get());
            if(placement==null) return Map.of();
            var renderer=mchorse.bbs_mod.forms.FormUtilsClient.getRenderer(form);
            if(renderer==null) return Map.of();
            if(renderer instanceof mchorse.bbs_mod.forms.renderers.ModelFormRenderer modelRenderer)
                modelRenderer.ensureAnimator(transition);
            var matrices=renderer.collectMatrices(entity,transition);
            var result=new HashMap<String,Vector3f>();
            for(String bone : bones == null ? RigKinematics.parents(RigProfiles.configured(form)).keySet() : bones) {
                var cached=matrices.get(bone);
                var matrix=cached==null?null:cached.origin();
                if(matrix!=null && matrix.isFinite()) {
                    var point=placement.transformPosition(matrix.getTranslation(new Vector3f()));
                    if(point.isFinite()) result.put(bone,point);
                }
            }
            return result;
        });
    }
    static Matrix4f modelFrame(UIFilmController controller,mchorse.bbs_mod.film.replays.Replay replay) {
        return KimodoRootNodes.withActor(controller,replay,() -> {
            var entity=controller.getEntities().get(replay.getId());
            if(entity==null||!(entity.getForm() instanceof ModelForm form))throw new IllegalArgumentException("Actor unavailable");
            float transition=controller.panel.getRunner().getTransition(0);
            var placement=mchorse.bbs_mod.film.FilmMatrices.getAnchorMatrix(controller.getEntities(),entity,replay,0,0,0,transition,form.anchor.get());
            var renderer=mchorse.bbs_mod.forms.FormUtilsClient.getRenderer(form);
            if(renderer instanceof mchorse.bbs_mod.forms.renderers.ModelFormRenderer modelRenderer)modelRenderer.ensureAnimator(transition);
            if(renderer==null)throw new IllegalArgumentException("Model renderer unavailable");
            var cached=renderer.collectMatrices(entity,transition).get("");
            var root=cached==null?null:cached.matrix();
            if(placement==null||root==null)throw new IllegalArgumentException("Model frame unavailable");
            return new Matrix4f(placement).mul(root).rotateY((float)java.lang.Math.PI);
        });
    }
    private static void drawPoints(KimodoSkeletonStroke stroke,Matrix4f view,Map<String,Vector3f> points,Map<String,String> parents,int color,float alpha,Set<String> frozen) {
        if (alpha <= 0 || points.isEmpty()) return;
        float width = KimodoSettings.skeletonWidth.get();
        var start = new Vector3f();
        var end = new Vector3f();
        float r=mchorse.bbs_mod.utils.colors.Colors.getR(color);
        float g=mchorse.bbs_mod.utils.colors.Colors.getG(color);
        float b=mchorse.bbs_mod.utils.colors.Colors.getB(color);
        for(var entry:parents.entrySet()) {
            if(entry.getValue()==null)continue;
            var a=points.get(entry.getKey());var c=points.get(entry.getValue());
            if(a==null || c==null)continue;
            boolean locked = frozen.contains(entry.getKey());
            stroke.line(view.transformPosition(a,start),view.transformPosition(c,end),width,
                locked?.80F:r,locked?.53F:g,locked?1F:b,alpha);
        }
        if (!KimodoSettings.skeletonNodes.get()) return;
        float size = KimodoSettings.skeletonNodeSize.get();
        boolean fixed = KimodoSettings.skeletonNodesFixed.get();
        for(String bone:parents.keySet()) {
            var point=points.get(bone);
            boolean locked=frozen.contains(bone);
            if(point!=null)stroke.node(view.transformPosition(point,start),size,fixed,
                locked?.80F:r,locked?.53F:g,locked?1F:b,alpha);
        }
    }
}
