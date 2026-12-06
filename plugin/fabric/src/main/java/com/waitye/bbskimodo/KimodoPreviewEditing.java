package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.film.replays.tracks.*;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.settings.values.base.BaseValue;
import mchorse.bbs_mod.utils.keyframes.*;
import mchorse.bbs_mod.utils.pose.*;
import org.joml.Quaternionf;

/** UI-only capture. Import, paste and bake continue to use their supplied values. */
public final class KimodoPreviewEditing {
    private KimodoPreviewEditing() {}

    public static Object seed(KeyframeChannel<?> channel,float tick,Object fallback) {
        BaseValue owner=channel;
        while(owner!=null && !(owner instanceof Replay)) owner=owner.getParent();
        if(!(owner instanceof Replay replay) || !(replay.form.get() instanceof ModelForm form)) return fallback;
        var id=replay.properties.tracks.entrySet().stream().filter(e->e.getValue()==channel).map(Map.Entry::getKey).findFirst().orElse(null);
        if(id==null || !id.formPath().isEmpty()) return fallback;
        boolean bone=id.kind()==TrackKind.BONE && RigProfiles.channels(form).contains(id.subject());
        boolean whole=id.kind()==TrackKind.PROPERTY && id.subject().equals("pose");
        if(!bone && !whole) return fallback;
        var pose=KimodoMainPreview.sample(replay,tick);
        if(pose==null) return fallback;
        if(bone) return pose.transforms.containsKey(id.subject()) ? pose.transforms.get(id.subject()).copy() : fallback;
        Pose result=fallback instanceof Pose p?p.copy():new Pose();
        pose.transforms.forEach((n,t)->result.transforms.put(n,(PoseTransform)t.copy()));
        return result;
    }

    /** Keys edit the generated pose locally. Residuals fade within five ticks, never
     * replacing the whole clip with the interpolation of sparse authored tracks. */
    static void overlay(Replay replay,MotionClip clip,float local,float absolute,Pose pose) {
        if(!(replay.form.get() instanceof ModelForm form)) return;
        var profile=RigProfiles.configured(form);
        for(String bone:clip.bones()) {
            var channel=replay.properties.get(TrackId.bone("",bone));
            if(channel==null || channel.isEmpty()) continue;
            float source=channel.getSourceTick(absolute);
            var keys=new ArrayList<Keyframe<?>>();
            for(Object raw:channel.getKeyframes()) if(raw instanceof Keyframe<?> key && key.getValue() instanceof PoseTransform
                && !KimodoTimelineOverlay.isUneditedGenerated(replay,bone,key)) keys.add(key);
            var transform=pose.transforms.get(bone);if(transform==null)continue;
            var rotation=transform.createRotation();
            for(int i=0;i<keys.size();i++) {
                var key=keys.get(i);float distance=source-key.getTick();
                float radius=5F;
                if(distance<0 && i>0) radius=Math.min(radius,key.getTick()-keys.get(i-1).getTick());
                if(distance>0 && i+1<keys.size()) radius=Math.min(radius,keys.get(i+1).getTick()-key.getTick());
                if(Math.abs(distance)>=radius || radius<=0)continue;
                var authored=(PoseTransform)key.getValue();
                if(Math.abs(distance)<.0001F) {var exact=(PoseTransform)authored.copy();exact.fix=1F;pose.transforms.put(bone,exact);break;}
                float keyLocal=local-distance;
                if(keyLocal<clip.frames().get(0).tick() || keyLocal>clip.frames().get(clip.frames().size()-1).tick())continue;
                var base=MotionClipSampler.sample(clip,keyLocal).bones().get(bone);if(base==null)continue;
                float weight=1-Math.abs(distance)/radius;weight=weight*weight*(3-2*weight);
                var delta=RigProfiles.rotation(profile,bone,authored).mul(new Quaternionf(base.q()[0],base.q()[1],base.q()[2],base.q()[3]).invert());
                rotation.premul(new Quaternionf().slerp(delta,weight));
                transform.translate.add((authored.translate.x-base.t()[0])*weight,(authored.translate.y-base.t()[1])*weight,(authored.translate.z-base.t()[2])*weight);
                transform.scale.add((authored.scale.x-base.s()[0])*weight,(authored.scale.y-base.s()[1])*weight,(authored.scale.z-base.s()[2])*weight);
                transform.rotationMode=Transform.RotationMode.QUATERNION;transform.rotate.set(0,0,0);transform.quat.set(rotation);
            }
        }
    }
}
