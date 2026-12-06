package com.waitye.bbskimodo;

import mchorse.bbs_mod.film.replays.Replay;
import mchorse.bbs_mod.settings.values.base.BaseValue;
import mchorse.bbs_mod.settings.values.IValueListener;

final class KimodoFullBodyMove {
    static boolean move(Replay replay,float from,float to) {
        if(!Float.isFinite(to) || to<0 || to>1000000 || from==to) return false;
        var channels=replay.properties.tracks.entrySet().stream().filter(e -> (replay.form.get() instanceof mchorse.bbs_mod.forms.forms.ModelForm form && MotionContinuation.isMappedTrack(e.getKey(),form))
            && e.getValue().getKeyframes().stream().anyMatch(k -> ((mchorse.bbs_mod.utils.keyframes.Keyframe<?>)k).getTick()==from)).map(java.util.Map.Entry::getValue).toList();
        if(channels.isEmpty()) return false;
        for(var channel:channels) {
            if(channel.getKeyframes().stream().anyMatch(k -> ((mchorse.bbs_mod.utils.keyframes.Keyframe<?>)k).getTick()==to))
                throw new IllegalArgumentException(KimodoText.text("full_body_collision"));
            for(Object item:channel.getKeyframes()) {
                var key=(mchorse.bbs_mod.utils.keyframes.Keyframe<?>)item;
                if(key.getTick()==from && channel.constrainKeyframeTick(key,to)!=to)
                    throw new IllegalArgumentException(KimodoText.text("full_body_collision"));
            }
        }
        BaseValue.edit(replay,IValueListener.FLAG_UNMERGEABLE,ignored -> {
            for(var channel:channels) {
                for(Object item:channel.getKeyframes()) {var k=(mchorse.bbs_mod.utils.keyframes.Keyframe<?>)item;if(k.getTick()==from)k.setTick(to);} channel.sort();
            }
            if(replay instanceof KimodoReplayAccess access) {
                var model=access.kimodo$timeline();
                model.replaceStripsPreservingSelection(model.strips().stream().map(s -> s.withGeneratedKeys(s.generatedKeys().stream()
                    .map(k -> k.tick()==from ? new KimodoTimelineModel.GeneratedKey(k.bone(),to,k.q(),k.t(),k.s(),k.category()) : k).toList())).toList());
                access.kimodo$timelineData().fromData(new mchorse.bbs_mod.data.types.StringType(model.toJson().toString()));
            }
        });
        return true;
    }
}
