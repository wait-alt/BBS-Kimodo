package com.waitye.bbskimodo;

import java.util.*;
import org.joml.*;

/** Detached FK matching BBS editable channels. Positions are in BBS model render space (blocks). */
final class RigKinematics {
    static Map<String,Vector3f> points(RigProfile p,Map<String,MotionClip.Value> pose) {
        var transforms=new HashMap<String,Matrix4f>();var rest=new HashMap<String,Quaternionf>();
        var bones=new HashMap<String,RigProfile.Bone>();var result=new LinkedHashMap<String,Vector3f>();
        boolean cubic=p.backend().equals("cubic");
        for(var b:p.skeleton()) {
            bones.put(b.name(),b);var parent=b.parent()==null?new Matrix4f():new Matrix4f(transforms.get(b.parent()));
            var parentRest=b.parent()==null?new Quaternionf():rest.get(b.parent());
            rest.put(b.name(),new Quaternionf(parentRest).mul(b.rest().quat()));
            var v=pose.get(b.name());var t=v==null?new Vector3f():new Vector3f(v.t());
            var q=v==null?new Quaternionf():new Quaternionf(v.q()[0],v.q()[1],v.q()[2],v.q()[3]);
            if(cubic) {
                var pivot=b.pivot().vec().div(16);
                parent.translate(-t.x/16,t.y/16,t.z/16).translate(pivot);
                result.put(b.name(),parent.getTranslation(new Vector3f()));
                parent.rotate(b.rest().quat()).rotate(q).scale(v==null?new Vector3f(1):new Vector3f(v.s())).translate(new Vector3f(pivot).negate());
            } else {
                var offset=b.pivot().vec();if(b.parent()!=null){offset.sub(bones.get(b.parent()).pivot().vec());new Quaternionf(parentRest).invert().transform(offset);}
                parent.translate(offset).rotate(b.rest().quat()).translate(t);
                result.put(b.name(),new Matrix4f().rotateY((float)java.lang.Math.PI).mul(parent).getTranslation(new Vector3f()));
                parent.rotate(q).scale(v==null?new Vector3f(1):new Vector3f(v.s()));
            }
            transforms.put(b.name(),parent);
        }
        return Map.copyOf(result);
    }
    static Map<String,String> parents(RigProfile p) {
        var result=new LinkedHashMap<String,String>();
        if(p==null)MotionClip.baseline().forEach((n,b)->result.put(n,b.parent()));
        else for(var b:p.skeleton())result.put(b.name(),b.parent());
        return result;
    }
    static Map<String,String> displayParents(RigProfile p) {
        if(p==null)return parents(null);
        var all=parents(p);var visible=new HashSet<String>();
        p.mapping().forEach((role,chain)->{if(RigSemantics.major(role))visible.add(chain.get(chain.size()-1));});
        var result=new LinkedHashMap<String,String>();
        for(var bone:p.skeleton())if(visible.contains(bone.name())) {
            String parent=bone.parent();while(parent!=null&&!visible.contains(parent))parent=all.get(parent);
            result.put(bone.name(),parent);
        }
        return result;
    }
}
