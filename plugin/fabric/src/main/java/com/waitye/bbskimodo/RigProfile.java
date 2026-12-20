package com.waitye.bbskimodo;

import com.google.gson.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.joml.Vector3f;
import org.joml.Quaternionf;

/** A model-specific, versioned contract. Textures and mutable runtime poses are not identity. */
public record RigProfile(String schema, String model, String backend, String fingerprint,
                         List<Bone> skeleton, Map<String,List<String>> mapping,
                         Map<String,Rotation> calibration, Map<String,String> helpers,
                         float pixelsPerUnit, float facingDegrees, float ground) {
    public static final String SCHEMA="bbs-kimodo-rig-profile/1";
    private static final Gson JSON=new GsonBuilder().serializeNulls().create();
    public record Vector(float x,float y,float z) {
        Vector(Vector3f v) {this(v.x,v.y,v.z);}
        Vector3f vec() {return new Vector3f(x,y,z);}
        public Vector {if(!Float.isFinite(x)||!Float.isFinite(y)||!Float.isFinite(z)||Math.max(Math.abs(x),Math.max(Math.abs(y),Math.abs(z)))>1000000)throw new IllegalArgumentException("无效骨骼向量");}
    }
    public record Rotation(float x,float y,float z,float w) {
        Rotation(Quaternionf q) {this(q.x,q.y,q.z,q.w);}
        Quaternionf quat(){return new Quaternionf(x,y,z,w);}
        public Rotation {double n=x*x+y*y+z*z+w*w;if(!Double.isFinite(n)||Math.abs(n-1)>.001)throw new IllegalArgumentException("静止/校准四元数未归一化");}
    }
    /** Local rest frame, and model-space pivot used for calibration/ground diagnostics. */
    public record Bone(String name,String parent,Vector pivot,Rotation rest,Vector scale,boolean degrees) {
        public Bone {if(name==null||name.isBlank()||name.length()>512||parent!=null&&parent.length()>512||pivot==null||rest==null||scale==null)throw new IllegalArgumentException("无效骨骼定义");
            if(scale.x<=0||scale.y<=0||scale.z<=0||scale.vec().distance(1,1,1)>.001)throw new IllegalArgumentException("当前适配仅支持单位静止缩放: "+name);}
    }
    public RigProfile {
        if(!SCHEMA.equals(schema)||model==null||model.isBlank()||model.length()>1024||!Set.of("cubic","bobj").contains(backend)
            ||fingerprint==null||!fingerprint.matches("[0-9a-f]{64}")||skeleton==null||skeleton.isEmpty()||skeleton.size()>1024
            ||mapping==null||calibration==null||helpers==null||!Float.isFinite(pixelsPerUnit)||pixelsPerUnit<=.001||pixelsPerUnit>100000
            ||!Float.isFinite(facingDegrees)||Math.abs(facingDegrees)>360||!Float.isFinite(ground)||Math.abs(ground)>100000)
            throw new IllegalArgumentException("无效骨架适配定义");
        skeleton=List.copyOf(skeleton);var names=new HashSet<String>();
        for(var b:skeleton)if(!names.add(b.name)||b.parent!=null&&!names.contains(b.parent))throw new IllegalArgumentException("骨骼重复、循环或父链顺序错误: "+b.name);
        var maps=new TreeMap<String,List<String>>();var used=new HashSet<String>();var owners=new HashMap<String,String>();
        for(var entry:new TreeMap<>(mapping).entrySet()) {
            if(!RigSemantics.valid(entry.getKey())||entry.getValue()==null||entry.getValue().isEmpty()||entry.getValue().size()>32)throw new IllegalArgumentException("无效语义关节链");
            var chain=List.copyOf(entry.getValue());String previous=null;
            for(String b:chain) {
                if(!names.contains(b))throw new IllegalArgumentException("目标模型中找不到骨骼「"+b+"」（"+RigSemantics.label(entry.getKey())+"）；请重新选骨或重新捕获结构");
                String owner=owners.putIfAbsent(b,entry.getKey());
                if(owner!=null)throw new IllegalArgumentException(owner.equals(entry.getKey())
                    ?"「"+b+"」在 "+RigSemantics.label(owner)+" 的关节链中重复；同一骨骼只需添加一次"
                    :"「"+b+"」同时映射到 "+RigSemantics.label(owner)+" 和 "+RigSemantics.label(entry.getKey())+"；请清空原关节，或使用指派将骨骼移至当前关节");
                used.add(b);
                if(previous!=null&&!ancestor(skeleton,previous,b))throw new IllegalArgumentException("关节链不是祖先顺序: "+b);previous=b;}
            maps.put(entry.getKey(),chain);
        }
        mapping=Collections.unmodifiableMap(maps);calibration=Collections.unmodifiableMap(new TreeMap<>(calibration));helpers=Collections.unmodifiableMap(new TreeMap<>(helpers));
        if(!calibration.keySet().stream().allMatch(RigSemantics::valid)||calibration.containsValue(null))throw new IllegalArgumentException("未知校准关节");
        for(var e:helpers.entrySet())if(!names.contains(e.getKey())||used.contains(e.getKey())||e.getValue()==null
            || !Set.of("keep","ignore").contains(e.getValue())&&(!e.getValue().startsWith("follow:")||!RigSemantics.valid(e.getValue().substring(7))))throw new IllegalArgumentException("无效辅助骨骼策略");
        if(!fingerprint.equals(structureHash(backend,skeleton)))throw new IllegalArgumentException("骨架结构指纹不符");
    }
    static boolean ancestor(List<Bone> bones,String parent,String child) {
        var by=new HashMap<String,Bone>();bones.forEach(b->by.put(b.name,b));
        for(String n=child;n!=null;n=by.get(n).parent)if(n.equals(parent))return true;return false;
    }
    public void requireComplete() {
        // Canonical inference remains complete; a target model may have fewer joints.
        if(!mapping.containsKey("Move_X"))throw new IllegalArgumentException("请映射根运动节点；其余关节均可留空");
        if(mapping.get("Move_X").size()!=1)throw new IllegalArgumentException("根运动必须指定一个骨骼");
        String root=root();for(String b:targetBones())if(!ancestor(skeleton,root,b))throw new IllegalArgumentException("根运动节点不是所有映射骨骼的祖先: "+b);
        for(String side:List.of("left","right"))for(var pair:List.of(List.of("arm","elbow"),List.of("leg","knee")))
            if(mapping.containsKey(side+"_"+pair.get(0))&&mapping.containsKey(side+"_"+pair.get(1))
                &&!ancestor(skeleton,last(side+"_"+pair.get(0)),mapping.get(side+"_"+pair.get(1)).get(0)))throw new IllegalArgumentException("肢体父链不符: "+side+" "+pair);
    }
    List<String> diagnostics() {
        var warnings=new ArrayList<String>();
        mapping.forEach((role,chain)->{if(role.startsWith("left_")||role.startsWith("right_")){
            String other=role.startsWith("left_")?"right":"left";
            if(chain.stream().anyMatch(n->n.toLowerCase(Locale.ROOT).contains(other)))warnings.add(role+" 的名称疑似属于另一侧，请检查视口");
        }});
        if(mapping.containsKey("head")&&mapping.containsKey("Move_X")){
            var by=new HashMap<String,Bone>();skeleton.forEach(b->by.put(b.name(),b));
            float height=by.get(last("head")).pivot.y-by.get(root()).pivot.y;
            if(height<=0)warnings.add("头部静止高度不高于根节点，请检查轴向与根映射");
        }
        return List.copyOf(warnings);
    }
    String last(String semantic){var chain=mapping.get(semantic);return chain==null?null:chain.get(chain.size()-1);}
    String root(){return last("Move_X");}
    Set<String> targetBones(){var result=new LinkedHashSet<String>();mapping.values().forEach(result::addAll);helpers.forEach((bone,policy)->{if(policy.startsWith("follow:"))result.add(bone);});return Collections.unmodifiableSet(result);}
    Set<String> groupBones(Set<String> semantics){var result=new LinkedHashSet<String>();mapping.forEach((s,chain)->{if(semantics.contains(RigSemantics.owner(s)))result.addAll(chain);});helpers.forEach((b,p)->{if(p.startsWith("follow:")&&semantics.contains(RigSemantics.owner(p.substring(7))))result.add(b);});return Set.copyOf(result);}
    Set<String> sampledBones(){var result=new HashSet<>(targetBones());var by=new HashMap<String,Bone>();skeleton.forEach(b->by.put(b.name,b));for(String b:List.copyOf(result))for(String n=by.get(b).parent;n!=null;n=by.get(n).parent)result.add(n);return Set.copyOf(result);}
    RigProfile helper(String bone,String policy){var values=new TreeMap<>(helpers);if(policy==null)values.remove(bone);else values.put(bone,policy);return new RigProfile(schema,model,backend,fingerprint,skeleton,mapping,calibration,values,pixelsPerUnit,facingDegrees,ground);}
    RigProfile forModel(String modelId){return new RigProfile(schema,modelId,backend,fingerprint,skeleton,mapping,calibration,helpers,pixelsPerUnit,facingDegrees,ground);}
    RigProfile withMapping(String semantic,List<String> bones) {var copy=new TreeMap<>(mapping);if(bones.isEmpty())copy.remove(semantic);else copy.put(semantic,List.copyOf(bones));return new RigProfile(schema,model,backend,fingerprint,skeleton,copy,calibration,helpers,pixelsPerUnit,facingDegrees,ground);}
    /** An explicit editor assignment moves ownership atomically; imported profiles remain strict. */
    RigProfile assignMapping(String semantic,List<String> bones) {
        var copy=new TreeMap<String,List<String>>();
        mapping.forEach((role,chain)->{if(!role.equals(semantic)){
            var remaining=chain.stream().filter(b->!bones.contains(b)).toList();if(!remaining.isEmpty())copy.put(role,remaining);
        }});
        if(!bones.isEmpty())copy.put(semantic,List.copyOf(bones));
        var policies=new TreeMap<>(helpers);bones.forEach(policies::remove);
        return new RigProfile(schema,model,backend,fingerprint,skeleton,copy,calibration,policies,pixelsPerUnit,facingDegrees,ground);
    }
    RigProfile clearMappings() {return new RigProfile(schema,model,backend,fingerprint,skeleton,Map.of(),calibration,helpers,pixelsPerUnit,facingDegrees,ground);}
    RigProfile calibrated(float unit,float facing,float floor,Map<String,Rotation> offsets) {return new RigProfile(schema,model,backend,fingerprint,skeleton,mapping,offsets,helpers,unit,facing,floor);}
    String hash(){return sha(toJson().toString());}
    JsonObject toJson(){return JSON.toJsonTree(this).getAsJsonObject();}
    static RigProfile parse(JsonObject json) {
        if(json.toString().length()>2*1024*1024||!json.keySet().equals(Set.of("schema","model","backend","fingerprint","skeleton","mapping","calibration","helpers","pixelsPerUnit","facingDegrees","ground")))throw new IllegalArgumentException("不支持或过大的 profile");
        try{return JSON.fromJson(json,RigProfile.class);}catch(RuntimeException e){throw new IllegalArgumentException("无法读取骨架适配: "+e.getMessage(),e);}
    }
    static String structureHash(String backend,List<Bone> bones){return sha(backend+"\n"+JSON.toJson(bones));}
    static String sha(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
}
