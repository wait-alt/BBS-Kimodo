package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.settings.values.IValueListener;
import mchorse.bbs_mod.settings.values.base.BaseValue;
import mchorse.bbs_mod.utils.keyframes.Keyframe;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.pose.PoseTransform;

/** Edits the independent replay root channel with native key styles and undo. */
final class KimodoRootNodes {
    private KimodoRootNodes() {}

    static org.joml.Matrix4f basis(mchorse.bbs_mod.ui.film.controller.UIFilmController controller, mchorse.bbs_mod.film.replays.Replay replay) {
        var entity=controller.getEntities().get(replay.getId());
        if(entity==null) throw new IllegalArgumentException("Actor entity unavailable");
        if(!(replay.form.get() instanceof mchorse.bbs_mod.forms.forms.ModelForm form))throw new IllegalArgumentException("Root ModelForm required");
        var profile=RigProfiles.resolve(form);
        if(profile!=null)return withActor(controller,replay,() -> {
            float transition=controller.panel.getRunner().getTransition(0);
            var renderer=mchorse.bbs_mod.forms.FormUtilsClient.getRenderer(form);
            if(renderer instanceof mchorse.bbs_mod.forms.renderers.ModelFormRenderer modelRenderer)
                modelRenderer.ensureAnimator(transition);
            var matrix=mchorse.bbs_mod.film.FilmMatrices.getBoneCompositeMatrix(controller.getEntities(),entity,replay,0,0,0,transition,"pose.bones."+profile.root(),false);
            if(matrix==null)throw new IllegalArgumentException("目标根节点不可用");
            var instance=mchorse.bbs_mod.BBSModClient.getModels().getModel(form.model.get());
            var bone=instance.model.getRigBones().stream().filter(b->b.getBoneName().equals(profile.root())).findFirst().orElseThrow();
            var t=new org.joml.Vector3f(bone.getBoneTransform().translate);
            if(bone instanceof mchorse.bbs_mod.cubic.data.model.ModelGroup group)t.sub(group.initial.translate);
            return channelBasis(matrix,profile.backend(),t.x,t.z);
        });
        var matrix=withActor(controller,replay,() -> {
            float transition=controller.panel.getRunner().getTransition(0);
            var renderer=mchorse.bbs_mod.forms.FormUtilsClient.getRenderer(entity.getForm());
            if(renderer instanceof mchorse.bbs_mod.forms.renderers.ModelFormRenderer modelRenderer)
                modelRenderer.ensureAnimator(transition);
            return mchorse.bbs_mod.film.FilmMatrices.getBoneCompositeMatrix(controller.getEntities(),entity,replay,
                0,0,0,transition,"pose.bones.anchor",true);
        });
        if(matrix==null) throw new IllegalArgumentException("Star anchor unavailable");
        matrix.rotateY((float)Math.PI).scale(-1F/16F,1F/16F,1F/16F);
        if(!matrix.isFinite() || Math.abs(matrix.determinant())<1e-9) throw new IllegalArgumentException("Invalid root coordinate frame");
        return matrix;
    }
    static org.joml.Matrix4f channelBasis(org.joml.Matrix4f origin,String backend,float x,float z) {
        var matrix=new org.joml.Matrix4f(origin);
        if(backend.equals("cubic"))matrix.rotateY((float)Math.PI).scale(-1F/16F,1F/16F,1F/16F);
        matrix.translate(-x,0,-z);
        if(!matrix.isFinite()||Math.abs(matrix.determinant())<1e-9)throw new IllegalArgumentException("无效根坐标系");
        return matrix;
    }

    /** Matrix walks run after other actors have rendered; never inherit their ambient pose context. */
    static <T> T withActor(mchorse.bbs_mod.ui.film.controller.UIFilmController controller,
                           mchorse.bbs_mod.film.replays.Replay replay, java.util.function.Supplier<T> operation) {
        var context=mchorse.bbs_mod.film.FilmControllerContext.instance;
        var entities=context.entities;var entity=context.entity;var previous=context.replay;
        try {
            context.entities=controller.getEntities();context.entity=context.entities.get(replay.getId());context.replay=replay;
            return operation.get();
        } finally {context.entities=entities;context.entity=entity;context.replay=previous;}
    }
    static org.joml.Vector3f world(org.joml.Matrix4f basis,double x,double z) {
        return basis.transformPosition(new org.joml.Vector3f((float)x,0,(float)z));
    }
    static org.joml.Vector3f local(org.joml.Matrix4f basis,double x,double z) {
        double det=basis.m00()*basis.m22()-basis.m20()*basis.m02();
        if(Math.abs(det)<1e-9) throw new IllegalArgumentException("Root plane is vertical");
        double dx=x-basis.m30(),dz=z-basis.m32();
        return new org.joml.Vector3f((float)((dx*basis.m22()-dz*basis.m20())/det),0,
            (float)((dz*basis.m00()-dx*basis.m02())/det));
    }

    static Keyframe<PoseTransform> key(mchorse.bbs_mod.film.replays.Replay replay,float tick) {
        if (!(replay instanceof KimodoReplayAccess access)) return null;
        return access.kimodo$root().getKeyframes().stream()
            .filter(k -> Math.abs(k.getTick()-tick)<.0001F).findFirst().orElse(null);
    }
    static boolean move(mchorse.bbs_mod.film.replays.Replay replay,float tick,double x,double z) {
        return move(replay,tick,x,z,IValueListener.FLAG_UNMERGEABLE);
    }
    static boolean move(mchorse.bbs_mod.film.replays.Replay replay,float tick,double x,double z,int flags) {
        var key=key(replay,tick);
        if(key==null || !Double.isFinite(x) || !Double.isFinite(z) || Math.abs(x)>4096 || Math.abs(z)>4096) return false;
        var next=(PoseTransform)key.getValue().copy(); next.translate.x=(float)x; next.translate.z=(float)z;
        if(next.translate.equals(key.getValue().translate)) return false;
        BaseValue.edit(((KimodoReplayAccess)replay).kimodo$root(), flags, ignored -> key.setValue(next));
        return true;
    }
    static PoseTransform sample(mchorse.bbs_mod.film.replays.Replay replay,float tick) {
        if (!(replay instanceof KimodoReplayAccess access) || access.kimodo$root().isEmpty()) return null;
        return access.kimodo$root().interpolate(tick);
    }
    static void insert(mchorse.bbs_mod.film.replays.Replay replay,float tick) {
        if (!(replay instanceof KimodoReplayAccess access) || key(replay,tick)!=null) return;
        PoseTransform pose=sample(replay,tick);
        if(pose==null) {
            String root=replay.form.get() instanceof mchorse.bbs_mod.forms.forms.ModelForm form?RigProfiles.root(form):"Move_X";
            mchorse.bbs_mod.utils.keyframes.KeyframeChannel<PoseTransform> old=replay.properties.get(TrackId.bone("",root));
            pose=old==null || old.isEmpty() ? new PoseTransform() : (PoseTransform)old.interpolate(tick).copy();
        }
        final PoseTransform initial=pose;
        BaseValue.edit(access.kimodo$root(),IValueListener.FLAG_UNMERGEABLE,ignored -> access.kimodo$root().insert(tick,initial));
    }

    static Keyframe<PoseTransform> key(FormProperties properties, float tick) {
        mchorse.bbs_mod.utils.keyframes.KeyframeChannel<PoseTransform> channel = properties.get(TrackId.bone("", "Move_X"));
        if (channel == null || channel.getFactory() != KeyframeFactories.POSE_TRANSFORM) return null;
        return channel.getKeyframes().stream().filter(k -> k.getTick() == tick).findFirst().orElse(null);
    }

    static boolean move(FormProperties properties, float tick, double x, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(z) || Math.abs(x) > 4096 || Math.abs(z) > 4096) return false;
        var key = key(properties, tick);
        if (key == null) return false;
        var next = (PoseTransform) key.getValue().copy();
        if (next.translate.x == (float) x && next.translate.z == (float) z) return false;
        next.translate.x = (float) x;
        next.translate.z = (float) z;
        BaseValue.edit(properties, IValueListener.FLAG_UNMERGEABLE, ignored -> key.setValue(next));
        return true;
    }
}
