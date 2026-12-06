package com.waitye.bbskimodo;

import java.util.*;
import org.joml.*;
import com.mojang.blaze3d.systems.RenderSystem;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.api.client.editor.FilmEditorTool;
import mchorse.bbs_mod.cubic.data.model.Model;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.ui.film.controller.UIFilmController;
import mchorse.bbs_mod.ui.framework.elements.overlay.UIOverlay;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.render.*;
import org.lwjgl.opengl.GL11;

/** Line skeletons only; ghost sampling uses detached forms and never poses a shared model. */
final class KimodoSkeletonTool extends FilmEditorTool {
    private final UIFilmController controller;
    private Object cachedReplay,cachedFilm;
    private String cachedProfile="";
    private List<Float> cachedTicks=List.of();
    private final List<Map<String,Vector3f>> ghosts=new ArrayList<>();
    private mchorse.bbs_mod.film.Film ghostFilm;
    private long nextGhostCheck;
    KimodoSkeletonTool(UIFilmController controller) {this.controller=controller;}
    @Override public void stopTool() {cachedReplay=null;cachedFilm=null;ghosts.clear();ghostFilm=null;}
    static List<Float> ghostTicks(mchorse.bbs_mod.film.replays.Replay replay) {
        return KimodoTimelineOverlay.mappedKeyTimes(replay).stream().map(Double::floatValue).toList();
    }
    @Override public void renderTool(WorldRenderContext context) {
        if(!KimodoSettings.skeleton.get() || controller.panel.isFlying()) return;
        var replay=controller.panel.replayEditor.getReplay();
        if(replay==null || !(replay.form.get() instanceof ModelForm form)) return;
        var instance=BBSModClient.getModels().getModel(form.model.get());
        if(instance==null) return;
        try {
            var profile=RigProfiles.resolve(form);
            String profileHash=profile==null?form.model.get():profile.hash();
            var parents=RigKinematics.displayParents(profile);
            var current=points(controller,replay);
            if(KimodoSettings.skeletonGhosts.get() && System.nanoTime()>=nextGhostCheck) {
                nextGhostCheck=System.nanoTime()+100_000_000L;
                var ticks=ghostTicks(replay);
                var film=controller.panel.getData();
                var data=film==null?null:film.replays.toData();
                if(cachedReplay!=replay || !profileHash.equals(cachedProfile) || !Objects.equals(data,cachedFilm) || !ticks.equals(cachedTicks)) {
                    ghosts.clear();ghostFilm=null;
                    ghostFilm=film;cachedProfile=profileHash;cachedReplay=replay;cachedFilm=data==null?null:data.copy();cachedTicks=List.copyOf(ticks);
                }
            }
            // Populate large marker sets over multiple frames instead of blocking a viewport.
            if(KimodoSettings.skeletonGhosts.get() && cachedReplay==replay && ghostFilm!=null) {
                long deadline=System.nanoTime()+4_000_000L;
                for(int count=0;count<4 && ghosts.size()<cachedTicks.size();count++) {
                    ghosts.add(ghostPoints(ghostFilm,replay,cachedTicks.get(ghosts.size())));
                    if(System.nanoTime()>=deadline)break;
                }
            }
            var camera=context.camera().getPos();
            var view=new Matrix4f(context.matrixStack().peek().getPositionMatrix()).translate(-(float)camera.x,-(float)camera.y,-(float)camera.z);
            boolean depth=GL11.glIsEnabled(GL11.GL_DEPTH_TEST),write=GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK),cull=GL11.glIsEnabled(GL11.GL_CULL_FACE);
            RenderSystem.disableDepthTest();RenderSystem.depthMask(false);RenderSystem.disableCull();
            try {
                RenderSystem.setShader(GameRenderer::getPositionColorProgram);
                var builder=Tessellator.getInstance().getBuffer();builder.begin(VertexFormat.DrawMode.QUADS,VertexFormats.POSITION_COLOR);
                int[] viewport=new int[4];GL11.glGetIntegerv(GL11.GL_VIEWPORT,viewport);
                var stroke=new KimodoSkeletonStroke(builder,RenderSystem.getProjectionMatrix(),RenderSystem.getModelViewMatrix(),viewport[2],viewport[3]);
                if(KimodoSettings.skeletonGhosts.get() && cachedReplay==replay) for(int i=0;i<ghosts.size();i++) {
                    if(java.lang.Math.abs(cachedTicks.get(i)-controller.panel.getCursor(0))<.001F)continue;
                    drawPoints(stroke,view,ghosts.get(i),parents,.8F,.48F,.18F);
                }
                drawPoints(stroke,view,current,parents,.2F,1F,.95F);
                BufferRenderer.drawWithGlobalProgram(builder.end());
            } finally {RenderSystem.depthMask(write);if(depth)RenderSystem.enableDepthTest();else RenderSystem.disableDepthTest();if(cull)RenderSystem.enableCull();else RenderSystem.disableCull();}
        } catch(RuntimeException ignored) { /* Unsupported models must not disable the editor. */ }
    }
    /** Each marker has its own detached actors, placement, form tracks and anchor context.
     * Neither viewport is sought and no live entity or saved form is edited. */
    static Map<String,Vector3f> ghostPoints(mchorse.bbs_mod.film.Film film,mchorse.bbs_mod.film.replays.Replay selected,float tick) {
        var entities=new LinkedHashMap<String,mchorse.bbs_mod.forms.entities.IEntity>();
        for(var replay:film.replays.getList()) {
            var entity=new mchorse.bbs_mod.forms.entities.StubEntity(net.minecraft.client.MinecraftClient.getInstance().world);
            var form=mchorse.bbs_mod.forms.FormUtils.copy(replay.form.get());if(form==null)continue;
            entity.setForm(form);replay.keyframes.apply(tick,entity);
            replay.properties.apply(mchorse.bbs_mod.film.replays.tracks.TrackContext.frame(form,0,null),tick,1);
            if(form instanceof ModelForm model) {
                var pose=KimodoMainPreview.sample(replay,tick);
                if(pose!=null) {var merged=model.pose.get().copy();merged.transforms.putAll(pose.transforms);model.pose.setRuntimeValue(merged);}
                var root=KimodoRootNodes.sample(replay,tick);
                if(pose==null && root!=null){var merged=model.pose.get().copy();var t=merged.transforms.computeIfAbsent(RigProfiles.rootName(model),unused->new mchorse.bbs_mod.utils.pose.PoseTransform());t.translate.x=root.translate.x;t.translate.z=root.translate.z;model.pose.setRuntimeValue(merged);}
            }
            entities.put(replay.getId(),entity);
        }
        var context=mchorse.bbs_mod.film.FilmControllerContext.instance;
        var oldEntities=context.entities;var oldEntity=context.entity;var oldReplay=context.replay;
        try {
            var entity=entities.get(selected.getId());if(entity==null || !(entity.getForm() instanceof ModelForm form))return Map.of();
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
    static Map<String,Vector3f> points(UIFilmController controller,mchorse.bbs_mod.film.replays.Replay replay) {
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
            for(String bone:RigKinematics.parents(RigProfiles.configured(form)).keySet()) {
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
    private static void drawPoints(KimodoSkeletonStroke stroke,Matrix4f view,Map<String,Vector3f> points,Map<String,String> parents,float r,float g,float b) {
        for(var entry:parents.entrySet()) {
            if(entry.getValue()==null)continue;
            var a=points.get(entry.getKey());var c=points.get(entry.getValue());
            if(a!=null && c!=null)stroke.line(view.transformPosition(new Vector3f(a)),view.transformPosition(new Vector3f(c)),KimodoSettings.skeletonWidth.get(),r,g,b);
        }
        if(KimodoSettings.skeletonNodes.get())for(String bone:parents.keySet()) {
            var point=points.get(bone);if(point!=null)stroke.node(view.transformPosition(new Vector3f(point)),KimodoSettings.skeletonNodeSize.get(),KimodoSettings.skeletonNodesFixed.get(),r,g,b);
        }
    }
}
