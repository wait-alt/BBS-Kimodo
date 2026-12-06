package com.waitye.bbskimodo;

import java.util.*;
import mchorse.bbs_mod.cubic.IModel;
import mchorse.bbs_mod.cubic.RigBone;
import mchorse.bbs_mod.cubic.data.model.ModelGroup;
import mchorse.bbs_mod.bobj.BOBJBone;
import org.joml.Vector3f;
import org.joml.Quaternionf;

/** Read-only structure capture. Never resets/poses the shared model to discover its rest frame. */
final class RigModelAdapter {
    static RigProfile inspect(String modelId,IModel model) {
        if(model==null)throw new IllegalArgumentException("模型未加载");
        var bones=new ArrayList<RigProfile.Bone>();String backend=null;
        for(RigBone bone:model.getRigBones()) {
            String kind;Vector3f pivot,scale;Quaternionf rest;
            if(bone instanceof ModelGroup g) {
                kind="cubic";pivot=new Vector3f(g.initial.translate);scale=new Vector3f(g.initial.scale);
                rest=mchorse.bbs_mod.utils.joml.Matrices.toLocalRotationZYXDegrees(g.initial.rotate);
            } else if(bone instanceof BOBJBone b) {
                kind="bobj";pivot=b.boneMat.getTranslation(new Vector3f());scale=b.relBoneMat.getScale(new Vector3f());
                rest=b.relBoneMat.getUnnormalizedRotation(new Quaternionf()).normalize();
                if(Math.abs(b.relBoneMat.determinant3x3()-1)>.002)throw new IllegalArgumentException("不支持蒙皮静止帧的缩放/剪切: "+b.name);
            } else throw new IllegalArgumentException("尚未验证此骨骼后端: "+bone.getClass().getSimpleName());
            if(backend!=null&&!backend.equals(kind))throw new IllegalArgumentException("混合骨骼后端尚不支持");backend=kind;
            bones.add(new RigProfile.Bone(bone.getBoneName(),bone.getParentBone()==null?null:bone.getParentBone().getBoneName(),
                new RigProfile.Vector(pivot),new RigProfile.Rotation(rest),new RigProfile.Vector(scale),bone.isRotationInDegrees()));
        }
        if(bones.isEmpty())throw new IllegalArgumentException("模型没有可写骨骼");
        // Stable parent-first/name order: collection order is not a model identity.
        var sorted=new ArrayList<RigProfile.Bone>();var pending=new TreeMap<String,RigProfile.Bone>();for(var b:bones)pending.put(b.name(),b);
        var added=new HashSet<String>();while(!pending.isEmpty()){int count=pending.size();for(var b:List.copyOf(pending.values()))if(b.parent()==null||added.contains(b.parent())){sorted.add(b);added.add(b.name());pending.remove(b.name());}if(count==pending.size())throw new IllegalArgumentException("模型骨骼父链循环或断开");}
        return new RigProfile(RigProfile.SCHEMA,modelId,backend,RigProfile.structureHash(backend,sorted),sorted,Map.of(),Map.of(),Map.of(),backend.equals("bobj")?1:16,model.isFacingFlipped()?180:0,0);
    }
    static void verify(RigProfile profile,String modelId,IModel model) {
        var current=inspect(modelId,model);
        if(!profile.model().equals(modelId)||!profile.backend().equals(current.backend())||!profile.fingerprint().equals(current.fingerprint()))throw new IllegalArgumentException("模型结构已变化，请重新校验骨架适配");
        profile.requireComplete();
    }
}
