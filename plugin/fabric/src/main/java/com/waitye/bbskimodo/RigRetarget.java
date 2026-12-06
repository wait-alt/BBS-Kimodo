package com.waitye.bbskimodo;

import java.util.*;
import org.joml.Vector3f;
import org.joml.Quaternionf;
import org.joml.Matrix3f;

/** Global rest-relative rotation transport, followed by solving the actual target parent chain. */
final class RigRetarget {
    private static final Map<String,MotionClip.Bind> STAR=MotionClip.baseline();
    private static final Map<RigProfile,Map<String,Quaternionf>> ALIGNMENTS=new IdentityHashMap<>();
    private static Quaternionf rotation(float[] q){return new Quaternionf(q[0],q[1],q[2],q[3]);}
    private static MotionClip.Value value(Quaternionf q,Vector3f t){q.normalize();return new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},new float[]{t.x,t.y,t.z});}
    private static Map<String,Quaternionf> starWorld(Map<String,MotionClip.Value> pose) {
        var result=new HashMap<String,Quaternionf>();var pending=new TreeSet<>(STAR.keySet());
        while(!pending.isEmpty()){for(String name:List.copyOf(pending)) {var b=STAR.get(name);if(b.parent()!=null&&!result.containsKey(b.parent()))continue;
            var r=mchorse.bbs_mod.utils.joml.Matrices.toLocalRotationZYXDegrees(new Vector3f(b.rotate()[0],b.rotate()[1],b.rotate()[2]));
            if(pose!=null&&pose.containsKey(name))r.mul(rotation(pose.get(name).q()));
            result.put(name,b.parent()==null?r:new Quaternionf(result.get(b.parent())).mul(r));pending.remove(name);}}
        return result;
    }
    private static Map<String,Quaternionf> targetWorld(RigProfile p,Map<String,MotionClip.Value> pose) {
        var result=new HashMap<String,Quaternionf>();for(var b:p.skeleton()) {
            var q=b.rest().quat();if(pose!=null&&pose.containsKey(b.name()))q.mul(rotation(pose.get(b.name()).q()));
            result.put(b.name(),b.parent()==null?q:new Quaternionf(result.get(b.parent())).mul(q));
        }return result;
    }
    static Map<String,MotionClip.Value> forward(RigProfile p,Map<String,MotionClip.Value> canonical) {
        return forward(p,canonical,Map.of());
    }
    static Map<String,MotionClip.Value> forward(RigProfile p,Map<String,MotionClip.Value> canonical,Map<String,MotionClip.Value> context) {
        return forward(p,canonical,context,Map.of());
    }
    static Map<String,MotionClip.Value> forward(RigProfile p,Map<String,MotionClip.Value> canonical,Map<String,MotionClip.Value> context,Map<String,MotionClip.Value> soma) {
        p.requireComplete();var restStar=starWorld(null);var posedStar=starWorld(canonical);var restTarget=targetWorld(p,null);
        var desired=new HashMap<String,Quaternionf>();var facing=new Quaternionf().rotateY((float)Math.toRadians(p.facingDegrees()));
        for(var entry:p.mapping().entrySet()) {
            String semantic=entry.getKey();var chain=entry.getValue();
            var delta=sourceDelta(semantic,posedStar,restStar,soma);if(delta==null)continue;
            delta=new Quaternionf(facing).mul(delta).mul(new Quaternionf(facing).invert()).mul(alignment(p,semantic,facing));
            var correction=p.calibration().get(semantic);if(correction!=null)delta.mul(correction.quat());
            String parent=RigSemantics.parentRole(semantic);var from=parent==null?null:sourceDelta(parent,posedStar,restStar,soma);
            if(from==null)from=new Quaternionf();else from=new Quaternionf(facing).mul(from).mul(new Quaternionf(facing).invert());
            for(int i=0;i<chain.size();i++)desired.put(chain.get(i),new Quaternionf(from).slerp(delta,(i+1F)/chain.size()).mul(restTarget.get(chain.get(i))));
        }
        p.helpers().forEach((bone,policy)->{if(policy.startsWith("follow:")) {
            String semantic=policy.substring(7);var delta=sourceDelta(semantic,posedStar,restStar,soma);if(delta==null)return;
            delta=new Quaternionf(facing).mul(delta).mul(new Quaternionf(facing).invert()).mul(alignment(p,semantic,facing));
            var correction=p.calibration().get(semantic);if(correction!=null)delta.mul(correction.quat());
            desired.put(bone,delta.mul(restTarget.get(bone)));
        }});
        var result=new LinkedHashMap<String,MotionClip.Value>();var world=new HashMap<String,Quaternionf>();
        for(var b:p.skeleton()) {
            var parent=b.parent()==null?new Quaternionf():world.get(b.parent());
            var target=desired.get(b.name());var local=context.containsKey(b.name())?rotation(context.get(b.name()).q()):new Quaternionf();
            if(target!=null)local=new Quaternionf(b.rest().quat()).invert().mul(new Quaternionf(parent).invert()).mul(target).normalize();
            world.put(b.name(),new Quaternionf(parent).mul(b.rest().quat()).mul(local));
            if(target!=null || p.targetBones().contains(b.name())) {
                var t=new Vector3f();if(b.name().equals(p.root())){var raw=canonical.get("Move_X").t();t.set(-raw[0],raw[1],raw[2]).mul(p.pixelsPerUnit()/16F);facing.transform(t);t.y+=p.ground();
                    new Quaternionf(parent).invert().transform(t);
                    // Channel translation is before the channel rotation, in the root's rest frame.
                    if(p.backend().equals("bobj"))new Quaternionf(b.rest().quat()).invert().transform(t);else t.x=-t.x;}
                result.put(b.name(),value(local,t));
            }
        }return Map.copyOf(result);
    }
    private static Quaternionf sourceDelta(String role,Map<String,Quaternionf> posed,Map<String,Quaternionf> rest,Map<String,MotionClip.Value> soma) {
        if(posed.containsKey(role))return new Quaternionf(posed.get(role)).mul(new Quaternionf(rest.get(role)).invert());
        var v=soma.get(RigSemantics.source(role));return v==null?null:rotation(v.q());
    }
    /** Align segment directions, rather than assuming every target has Star's downward-arm rest pose. */
    static Quaternionf alignment(RigProfile p,String role,Quaternionf facing) {
        Map<String,Quaternionf> cached;
        synchronized(ALIGNMENTS){if(ALIGNMENTS.size()>32)ALIGNMENTS.clear();cached=ALIGNMENTS.computeIfAbsent(p,ignored->new HashMap<>());
            return new Quaternionf(cached.computeIfAbsent(role,ignored->computeAlignment(p,role,facing)));}
    }
    private static Quaternionf computeAlignment(RigProfile p,String role,Quaternionf facing) {
        if(role.equals("Move_X"))return new Quaternionf();
        String name=p.last(role);if(name==null)return new Quaternionf();
        var by=new HashMap<String,RigProfile.Bone>();p.skeleton().forEach(b->by.put(b.name(),b));
        // Cubic authored pivots precede parent rest rotations. Use evaluated rest
        // positions; raw pivot subtraction would miscalibrate rotated parent chains.
        var restPoints=new HashMap<String,Vector3f>();RigKinematics.points(p,Map.of()).forEach((n,v)->{
            var point=new Vector3f(v);if(p.backend().equals("bobj"))point.mul(-1,1,-1);restPoints.put(n,point);
        });
        var origin=restPoints.get(name);Vector3f target=null;
        String childRole=switch(role){case "torso_lower"->"torso";case "torso"->"head";case "left_arm"->"left_elbow";case "right_arm"->"right_elbow";case "left_leg"->"left_knee";case "right_leg"->"right_knee";
            case "left_elbow"->"soma:LeftHand";case "right_elbow"->"soma:RightHand";case "left_knee"->"soma:LeftFoot";case "right_knee"->"soma:RightFoot";default->null;};
        if(childRole!=null&&p.last(childRole)!=null)target=new Vector3f(restPoints.get(p.mapping().get(childRole).get(0))).sub(origin);
        // A jaw/eye child is not the head's longitudinal direction.
        if(role.equals("head")&&by.get(name).parent()!=null)target=new Vector3f(origin).sub(restPoints.get(by.get(name).parent()));
        if(target==null||target.lengthSquared()<1e-8F)for(var bone:p.skeleton())if(name.equals(bone.parent())&&!bone.name().toLowerCase(Locale.ROOT).matches(".*(twist|helper|ctrl|control|ik|pole).*")) {
            var direction=new Vector3f(restPoints.get(bone.name())).sub(origin);if(direction.lengthSquared()>1e-8F){target=direction;break;}
        }
        if((target==null||target.lengthSquared()<1e-8F)&&by.get(name).parent()!=null)target=new Vector3f(origin).sub(restPoints.get(by.get(name).parent()));
        if(target==null||target.lengthSquared()<1e-8F)return new Quaternionf();
        Vector3f source=null;
        if(STAR.containsKey(role)) {
            String endpoint=switch(role){case "torso_lower"->"torso";case "torso"->"head";case "left_arm"->"left_elbow";case "right_arm"->"right_elbow";case "left_leg"->"left_knee";case "right_leg"->"right_knee";case "left_elbow"->"left_arm_end";case "right_elbow"->"right_arm_end";case "left_knee"->"left_leg_end";case "right_knee"->"right_leg_end";default->null;};
            if(endpoint!=null){var a=STAR.get(role).origin();var b=STAR.get(endpoint).origin();source=new Vector3f(b[0]-a[0],b[1]-a[1],b[2]-a[2]);}
            else source=new Vector3f(0,1,0);
        } else {
            String joint=RigSemantics.source(role);for(var e:RigSemantics.PARENTS.entrySet())if(joint.equals(e.getValue())){source=new Vector3f(RigSemantics.REST.get(e.getKey())).sub(RigSemantics.REST.get(joint));break;}
        }
        if(source==null||source.lengthSquared()<1e-8F)return new Quaternionf();
        var sourceFront=facing.transform(new Vector3f(0,0,-1));facing.transform(source);
        var targetFront=new Vector3f(0,0,p.backend().equals("bobj")?1:-1);
        return new Quaternionf().setFromNormalized(basis(source,sourceFront).mul(basis(target,targetFront).transpose())).normalize();
    }
    private static Matrix3f basis(Vector3f direction,Vector3f front) {
        var axis=new Vector3f(direction).normalize();var normal=new Vector3f(front).sub(new Vector3f(axis).mul(axis.dot(front)));
        if(normal.lengthSquared()<1e-6F){normal.set(Math.abs(axis.y)<.9F?new Vector3f(0,1,0):new Vector3f(1,0,0));normal.sub(new Vector3f(axis).mul(axis.dot(normal)));}
        normal.normalize();return new Matrix3f().setColumn(0,axis).setColumn(1,normal).setColumn(2,new Vector3f(axis).cross(normal));
    }
    static Map<String,MotionClip.Value> inverse(RigProfile p,Map<String,MotionClip.Value> target) {
        p.requireComplete();var rest=targetWorld(p,null);var current=targetWorld(p,target);var starRest=starWorld(null);
        var desired=new HashMap<String,Quaternionf>();var extended=new LinkedHashMap<String,MotionClip.Value>();
        var facing=new Quaternionf().rotateY((float)Math.toRadians(p.facingDegrees()));
        for(var mapping:p.mapping().entrySet()) {
            String semantic=mapping.getKey(),bone=mapping.getValue().get(mapping.getValue().size()-1);
            var delta=new Quaternionf(current.get(bone)).mul(new Quaternionf(rest.get(bone)).invert());
            var correction=p.calibration().get(semantic);if(correction!=null)delta.mul(correction.quat().invert());
            delta.mul(alignment(p,semantic,facing).invert());
            delta=new Quaternionf(facing).invert().mul(delta).mul(facing);
            if(MotionClip.BONES.contains(semantic))desired.put(semantic,delta.mul(starRest.get(semantic)));
            else extended.put(semantic,value(delta,new Vector3f()));
        }
        var result=new LinkedHashMap<String,MotionClip.Value>();var pending=new TreeSet<>(STAR.keySet());var world=new HashMap<String,Quaternionf>();
        while(!pending.isEmpty())for(String bone:List.copyOf(pending)) {
            var b=STAR.get(bone);if(b.parent()!=null&&!world.containsKey(b.parent()))continue;
            var parent=b.parent()==null?new Quaternionf():world.get(b.parent());var local=mchorse.bbs_mod.utils.joml.Matrices.toLocalRotationZYXDegrees(new Vector3f(b.rotate()[0],b.rotate()[1],b.rotate()[2]));
            var targetWorld=desired.get(bone);var q=targetWorld==null?new Quaternionf():new Quaternionf(local).invert().mul(new Quaternionf(parent).invert()).mul(targetWorld).normalize();
            world.put(bone,new Quaternionf(parent).mul(local).mul(q));
            if(MotionClip.BONES.contains(bone)) {var t=new Vector3f();if(bone.equals("Move_X")&&target.containsKey(p.root())) {
                var raw=target.get(p.root()).t();t.set(raw[0],raw[1],raw[2]);if(p.backend().equals("bobj"))p.skeleton().stream().filter(n->n.name().equals(p.root())).findFirst().orElseThrow().rest().quat().transform(t);else t.x=-t.x;
                var targetRoot=p.skeleton().stream().filter(n->n.name().equals(p.root())).findFirst().orElseThrow();if(targetRoot.parent()!=null)current.get(targetRoot.parent()).transform(t);
                t.y-=p.ground();new Quaternionf(facing).invert().transform(t);t.mul(16F/p.pixelsPerUnit());t.x=-t.x;}
                result.put(bone,value(q,t));}pending.remove(bone);
        }
        result.putAll(extended);
        return Map.copyOf(result);
    }
}
