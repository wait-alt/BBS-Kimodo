package com.waitye.bbskimodo;

import java.lang.reflect.*;
import java.util.*;
import mchorse.bbs_mod.film.replays.*;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.settings.values.base.BaseValue;
import mchorse.bbs_mod.utils.pose.*;
import org.joml.*;

/** Rebase New IK's local solve delta onto the visible generated pose before its
 * existing atomic write. No temporary keys, film mutations or shared render state. */
public final class NewIKPreviewBridge {
    private NewIKPreviewBridge() {}
    private record Api(Method tick,Method before,Method after,Method rotationsBefore,Method rotationsAfter,Method stretch,
                       Method track,Method sampleTick,Method moved,Constructor<?> sample) {
        Api(Class<?> snapshot,Class<?> sample) throws ReflectiveOperationException {
            this(snapshot.getMethod("tick"),snapshot.getMethod("before"),snapshot.getMethod("after"),
                snapshot.getMethod("rotationsBefore"),snapshot.getMethod("rotationsAfter"),snapshot.getMethod("stretch"),
                sample.getMethod("track"),sample.getMethod("tick"),sample.getMethod("moved"),
                sample.getConstructor(TrackId.class,int.class,PoseTransform.class,boolean.class));
        }
    }
    private static Api api;
    @SuppressWarnings("unchecked")
    public static List<?> rebase(Object snapshot,FormProperties source,List<?> samples) {
        if(snapshot==null || source==null || samples==null || samples.isEmpty() || !NewIKCompat.runtime().compatible())return samples;
        BaseValue owner=source;while(owner!=null && !(owner instanceof Replay))owner=owner.getParent();
        if(!(owner instanceof Replay replay) || !(replay.form.get() instanceof ModelForm form))return samples;
        try {
            if(api==null)api=new Api(snapshot.getClass(),samples.get(0).getClass());
            float tick=((Number)api.tick.invoke(snapshot)).floatValue();
            var visible=KimodoMainPreview.sample(replay,tick);if(visible==null)return samples;
            Pose before=(Pose)api.before.invoke(snapshot),after=(Pose)api.after.invoke(snapshot);
            var initial=(Map<String,Quaternionf>)api.rotationsBefore.invoke(snapshot);
            var solved=(Map<String,Quaternionf>)api.rotationsAfter.invoke(snapshot);
            var stretch=(Map<String,Vector3f>)api.stretch.invoke(snapshot);
            var result=new ArrayList<Object>(samples.size());
            var profile=RigProfiles.configured(form);
            for(Object sample:samples) {
                TrackId id=(TrackId)api.track.invoke(sample);String bone=id.subject();
                var base=visible.transforms.get(bone);
                if(!id.formPath().isEmpty() || base==null){result.add(sample);continue;}
                var a=before.transforms.get(bone);var b=after.transforms.get(bone);
                if(a==null || b==null || !initial.containsKey(bone) || !solved.containsKey(bone))throw new IllegalStateException("Incomplete New IK preview capture: "+bone);
                var value=(PoseTransform)base.copy();
                var q=RigProfiles.rotation(profile,bone,base).mul(new Quaternionf(initial.get(bone)).invert()).mul(solved.get(bone)).normalize();
                value.rotationMode=Transform.RotationMode.QUATERNION;value.rotate.zero();value.quat.set(q);value.fix=1;
                value.translate.add(new Vector3f(b.translate).sub(a.translate));
                if(stretch.containsKey(bone))value.translate.add(stretch.get(bone));
                value.scale.add(new Vector3f(b.scale).sub(a.scale));
                if(!q.isFinite() || !value.translate.isFinite() || !value.scale.isFinite())throw new IllegalStateException("Invalid New IK preview transform: "+bone);
                result.add(api.sample.newInstance(id,api.sampleTick.invoke(sample),value,api.moved.invoke(sample)));
            }
            return result;
        } catch(ReflectiveOperationException error) {throw new IllegalStateException("Cannot capture New IK preview keyframes",error);}
    }
}
