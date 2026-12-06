package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.pose.Pose;

/** Absolute FK overrides belong to detached form identities, never the shared model instance. */
final class DetachedPose {
    private static final Map<ModelForm,Pose> POSES=new IdentityHashMap<>();
    private static boolean registered;
    static void set(ModelForm form,Pose pose) {
        if(!registered){registered=true;mchorse.bbs_mod.api.client.events.FormPoseEvents.MODEL_POSE.register((f,e,m,t,b,p)->{
            var value=POSES.get(f);if(value!=null){m.model.applyPose(value);m.clearChannels();}
        });}
        POSES.put(form,pose);form.bumpPoseVersion();
    }
    static void clear(ModelForm form){POSES.remove(form);}
}
