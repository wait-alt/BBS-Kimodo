package com.waitye.bbskimodo;

import java.util.*;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/** Numerical contracts independent of naming, rest pose, units and hierarchy. */
final class RigRegressionChecks {
    private static int checks;
    private static void check(boolean ok){checks++;if(!ok)throw new AssertionError("Rig check "+checks);}
    private static void reject(Runnable r){try{r.run();throw new AssertionError("Invalid rig accepted");}catch(IllegalArgumentException expected){checks++;}}
    static RigProfile profile(String backend) {
        var bones=new ArrayList<RigProfile.Bone>();var pending=new TreeSet<>(MotionClip.baseline().keySet());
        var names=new HashSet<String>();
        while(!pending.isEmpty())for(String n:List.copyOf(pending)) {
            var b=MotionClip.baseline().get(n);if(b.parent()!=null&&!names.contains(b.parent()))continue;
            String parent=b.parent()==null?null:"target_"+b.parent();
            if(n.equals("torso")){parent="spine_extra";bones.add(new RigProfile.Bone(parent,"target_"+b.parent(),new RigProfile.Vector(0,20,0),new RigProfile.Rotation(new Quaternionf().rotateX(.21F)),new RigProfile.Vector(1,1,1),backend.equals("cubic")));}
            bones.add(new RigProfile.Bone("target_"+n,parent,new RigProfile.Vector(b.origin()[0],b.origin()[1],b.origin()[2]),
                new RigProfile.Rotation(new Quaternionf().rotateXYZ(.13F,-.27F,.39F)),new RigProfile.Vector(1,1,1),backend.equals("cubic")));
            pending.remove(n);names.add(n);
        }
        bones.add(new RigProfile.Bone("twist","target_left_arm",new RigProfile.Vector(1,2,3),new RigProfile.Rotation(0,0,0,1),new RigProfile.Vector(1,1,1),backend.equals("cubic")));
        var mapping=new TreeMap<String,List<String>>();for(String n:MotionClip.BONES)mapping.put(n,List.of("target_"+n));
        mapping.put("torso",List.of("spine_extra","target_torso"));
        var p=new RigProfile(RigProfile.SCHEMA,"test/"+backend,backend,RigProfile.structureHash(backend,bones),bones,mapping,
            Map.of("head",new RigProfile.Rotation(new Quaternionf().rotateY(.17F))),Map.of("twist","follow:left_arm"),32,90,0);
        p.requireComplete();return p;
    }
    static void run(MotionClip clip) {
        recognition();nodeProjection();
        var poseValues=Map.of(
            "left_arm",new MotionClip.Value(new float[]{0,0,0,1},new float[3]),
            "soma:LeftHand",new MotionClip.Value(new float[]{0,0,0,1},new float[3]));
        var serialized=MotionContinuation.jsonSample(poseValues);
        check(serialized.getAsJsonObject("bones").has("left_arm")&&!serialized.getAsJsonObject("bones").has("soma:LeftHand"));
        check(serialized.getAsJsonObject("soma").has("LeftHand"));
        var canonicalFrame=MotionContinuation.jsonCanonicalSample(poseValues);
        check(canonicalFrame.has("bones")&&canonicalFrame.getAsJsonObject("bones").has("left_arm"));
        check(!canonicalFrame.has("left_arm")&&!canonicalFrame.has("soma"));
        check(RigSemantics.ROLES.size()==77);
        check(!RigSemantics.major("soma:LeftHandIndex1"));
        for(String backend:List.of("cubic","bobj")) {
            var p=profile(backend);check(RigProfile.parse(p.toJson()).hash().equals(p.hash()));
            var shared=p.forModel("shared/renamed-model");
            check(shared.model().equals("shared/renamed-model")&&shared.fingerprint().equals(p.fingerprint()));
            check(shared.mapping().equals(p.mapping())&&RigProfile.parse(shared.toJson()).equals(shared));
            mappingEdits(p);
            partialMappings(p,clip);
            var labels=Map.ofEntries(Map.entry("target_Move_X","Hips"),Map.entry("target_torso_lower","Spine"),Map.entry("spine_extra","Spine1"),Map.entry("target_torso","Spine2"),Map.entry("target_head","Head"),
                Map.entry("target_left_arm","LeftArm"),Map.entry("target_left_elbow","LeftForeArm"),Map.entry("target_right_arm","RightArm"),Map.entry("target_right_elbow","RightForeArm"),
                Map.entry("target_left_leg","LeftUpLeg"),Map.entry("target_left_knee","LeftLeg"),Map.entry("target_right_leg","RightUpLeg"),Map.entry("target_right_knee","RightLeg"));
            java.util.function.Function<String,String> rename=n->n==null?null:"mixamorig:"+labels.getOrDefault(n,n);
            var renamed=p.skeleton().stream().map(b->new RigProfile.Bone(rename.apply(b.name()),rename.apply(b.parent()),b.pivot(),b.rest(),b.scale(),b.degrees())).toList();
            var draft=new RigProfile(RigProfile.SCHEMA,"mixamo-fixture",backend,RigProfile.structureHash(backend,renamed),renamed,Map.of(),Map.of(),Map.of(),16,0,0);
            var recognized=RigProfiles.suggest(draft);recognized.requireComplete();check(recognized.last("left_leg").endsWith("LeftUpLeg"));check(recognized.last("left_knee").endsWith("LeftLeg"));
            check(p.groupBones(Set.of("left_arm","left_elbow")).contains("twist"));
            check(!p.helper("twist","keep").targetBones().contains("twist"));
            for(var f:clip.frames()) {
                var target=RigRetarget.forward(p,f.bones());var recovered=RigRetarget.inverse(p,target);
                for(String bone:MotionClip.BONES) {
                    var a=f.bones().get(bone);var b=recovered.get(bone);
                    check(Math.abs(new Quaternionf(a.q()[0],a.q()[1],a.q()[2],a.q()[3]).dot(new Quaternionf(b.q()[0],b.q()[1],b.q()[2],b.q()[3])))> .99999F);
                    check(new Vector3f(a.t()[0],a.t()[1],a.t()[2]).distance(b.t()[0],b.t()[1],b.t()[2])<.0001F);
                }
            }
            var target=RigProfiles.retarget(p,clip);check(target.bones().equals(p.targetBones()));
            var extended=p.withMapping("soma:LeftHand",List.of("target_left_arm_end"));extended.requireComplete();
            var q=new Quaternionf().rotateY(.7F);
            var first=new MotionClip.Frame(0,clip.frames().get(0).bones(),Map.of("LeftHand",new MotionClip.Value(new float[]{0,0,0,1},new float[3])));
            var last=new MotionClip.Frame(20,first.bones(),Map.of("LeftHand",new MotionClip.Value(new float[]{q.x,q.y,q.z,q.w},new float[3])));
            var source=new MotionClip(clip.bind(),List.of(first,last),"optional-joint-fixture");
            var loaded=MotionClip.parse(KimodoStoredMotion.encode(source));check(loaded.frames().get(1).soma().containsKey("LeftHand"));
            var middle=MotionClipSampler.sample(loaded,10).soma().get("LeftHand");check(Math.abs(new Quaternionf(middle.q()[0],middle.q()[1],middle.q()[2],middle.q()[3]).angle()-.35F)<.0001);
            check(KimodoStoredMotion.fit(KimodoStoredMotion.slice(loaded,5,15),20).frames().get(0).soma().containsKey("LeftHand"));
            var extTarget=RigProfiles.retarget(extended,loaded);check(extTarget.bones().size()==p.targetBones().size()+1);
            var handA=extTarget.frames().get(0).bones().get("target_left_arm_end").q();var handB=extTarget.frames().get(1).bones().get("target_left_arm_end").q();
            check(Math.abs(new Quaternionf(handA[0],handA[1],handA[2],handA[3]).dot(new Quaternionf(handB[0],handB[1],handB[2],handB[3])))<.99F);
            var extensionPose=RigRetarget.forward(extended,first.bones(),Map.of(),last.soma());
            var extensionRoundTrip=RigRetarget.inverse(extended,extensionPose).get("soma:LeftHand");
            check(extensionRoundTrip!=null&&Math.abs(new Quaternionf(extensionRoundTrip.q()[0],extensionRoundTrip.q()[1],extensionRoundTrip.q()[2],extensionRoundTrip.q()[3]).dot(q))>.99999F);
            check(MotionClip.parse(KimodoStoredMotion.encode(target)).profile().hash().equals(p.hash()));
            reject(()->p.withMapping("right_arm",p.mapping().get("left_arm")));
            reject(()->p.helper("twist","follow:unknown"));
            reject(()->p.withMapping("Move_X",List.of()).requireComplete());
            var bad=p.toJson();bad.addProperty("fingerprint","0".repeat(64));reject(()->RigProfile.parse(bad));
        }
        System.out.println("BBS_KIMODO_RIG_OK "+checks);
    }
    private static void mappingEdits(RigProfile p) {
        var cleared=p.withMapping("head",List.of());
        check(!cleared.mapping().containsKey("head")&&cleared.mapping().size()==p.mapping().size()-1);
        check(RigProfile.parse(cleared.toJson()).mapping().equals(cleared.mapping()));
        cleared.requireComplete();check(true);
        check(p.clearMappings().mapping().isEmpty());
        check(p.clearMappings().skeleton().equals(p.skeleton())&&p.clearMappings().calibration().equals(p.calibration()));
        var moved=p.assignMapping("soma:LeftShoulder",p.mapping().get("left_arm"));
        check(!moved.mapping().containsKey("left_arm")&&moved.last("soma:LeftShoulder").equals(p.last("left_arm")));
        check(moved.mapping().get("right_arm").equals(p.mapping().get("right_arm")));
        var restored=moved.assignMapping("left_arm",p.mapping().get("left_arm"));
        check(restored.equals(p));
        check(p.assignMapping("left_arm",p.mapping().get("left_arm")).equals(p));
        var helper=p.assignMapping("soma:LeftShoulder",List.of("twist"));
        check(!helper.helpers().containsKey("twist")&&helper.last("soma:LeftShoulder").equals("twist"));
        var split=p.assignMapping("soma:Spine2",List.of("spine_extra"));
        check(split.mapping().get("torso").equals(List.of("target_torso")));
        var full=p.toJson().toString();
        for(var entry:List.of(Map.entry("missing-bone","找不到骨骼"),Map.entry(p.last("left_arm"),"同时映射到"))) {
            try{p.withMapping("right_arm",List.of(entry.getKey()));throw new AssertionError("Invalid mapping accepted");}
            catch(IllegalArgumentException expected){check(expected.getMessage().contains(entry.getValue()));}
        }
        try{p.withMapping("left_arm",List.of(p.last("left_arm"),p.last("left_arm")));throw new AssertionError("Duplicate chain accepted");}
        catch(IllegalArgumentException expected){check(expected.getMessage().contains("关节链中重复"));}
        check(full.equals(p.toJson().toString()));
    }
    private static void partialMappings(RigProfile p,MotionClip clip){
        var partial=p.withMapping("torso_lower",List.of()).withMapping("left_elbow",List.of()).withMapping("right_knee",List.of());
        partial.requireComplete();check(RigProfile.parse(partial.toJson()).equals(partial));
        var retargeted=RigProfiles.retarget(partial,clip);
        check(retargeted.bones().equals(partial.targetBones()));
        check(MotionClip.parse(KimodoStoredMotion.encode(retargeted)).profile().equals(partial));
        for(var f:clip.frames()){
            var target=RigRetarget.forward(partial,f.bones());var inverse=RigRetarget.inverse(partial,target);
            check(inverse.keySet().equals(MotionClip.BONES));
            for(String absent:List.of("torso_lower","left_elbow","right_knee")){
                check(!target.containsKey(p.last(absent)));
                check(Math.abs(new Quaternionf(inverse.get(absent).q()[0],inverse.get(absent).q()[1],inverse.get(absent).q()[2],inverse.get(absent).q()[3]).w)> .99999F);
            }
        }
        var rootOnly=p.clearMappings().withMapping("Move_X",p.mapping().get("Move_X")).helper("twist","ignore");rootOnly.requireComplete();
        var rootMotion=RigRetarget.forward(rootOnly,clip.frames().get(0).bones());check(rootMotion.keySet().equals(Set.of(p.root())));
        check(RigRetarget.inverse(rootOnly,rootMotion).size()==12);
        // A physically simplified model, not just empty mapping slots on a full skeleton.
        var removed=Set.of(p.last("torso_lower"),p.last("left_elbow"),p.last("right_knee"));
        var parents=new HashMap<String,String>();p.skeleton().forEach(b->parents.put(b.name(),b.parent()));
        var reduced=new ArrayList<RigProfile.Bone>();
        for(var b:p.skeleton())if(!removed.contains(b.name())){
            String parent=b.parent();while(parent!=null&&removed.contains(parent))parent=parents.get(parent);
            reduced.add(new RigProfile.Bone(b.name(),parent,b.pivot(),b.rest(),b.scale(),b.degrees()));
        }
        var simple=new RigProfile(p.schema(),p.model(),p.backend(),RigProfile.structureHash(p.backend(),reduced),reduced,partial.mapping(),partial.calibration(),partial.helpers(),p.pixelsPerUnit(),p.facingDegrees(),p.ground());
        simple.requireComplete();check(RigProfiles.retarget(simple,clip).bones().equals(simple.targetBones()));
        check(RigRetarget.inverse(simple,RigRetarget.forward(simple,clip.frames().get(0).bones())).size()==12);
        reject(()->partial.withMapping("left_elbow",List.of(p.last("right_elbow"))).requireComplete());
    }
    private static void nodeProjection(){
        var n=new KimodoRigNodes();var view=new org.joml.Matrix4f();var projection=new org.joml.Matrix4f().perspective((float)Math.PI/2,2,.1F,100);
        n.begin(10,20,400,200);n.add("far",new Vector3f(0,0,-4),view,projection);n.add("near",new Vector3f(0,0,-2),view,projection);
        n.add("behind",new Vector3f(0,0,2),view,projection);n.add("before-near",new Vector3f(0,0,-.01F),view,projection);
        n.add("beyond-far",new Vector3f(0,0,-101),view,projection);n.add("outside",new Vector3f(100,0,-2),view,projection);
        n.add("nan",new Vector3f(Float.NaN,0,0),view,projection);
        check(n.backToFront().size()==2);check("near".equals(n.hit(210,120)));check("near".equals(n.hit(216,120)));check(n.hit(218,120)==null);
        check(!n.matches(11,20,400,200)&&n.matches(10,20,400,200));
        n.begin(10,20,400,200);n.add("zoomed",new Vector3f(0,0,-40),view,projection);check("zoomed".equals(n.hit(216,120)));
        n.begin(10,20,400,200);n.add("right-up",new Vector3f(1,1,-2),view,projection);check("right-up".equals(n.hit(260,70)));
        n.clear();check(n.hit(260,70)==null&&n.backToFront().isEmpty());
    }
    private static void recognition() {
        var names=Map.ofEntries(Map.entry("Hips","Pelvis"),Map.entry("Spine1","Spine"),Map.entry("Chest","Chest"),
            Map.entry("LeftArm","L UpperArm"),Map.entry("LeftForeArm","L Forearm"),Map.entry("LeftLeg","L Thigh"),Map.entry("LeftShin","L Calf"),
            Map.entry("RightArm","R UpperArm"),Map.entry("RightForeArm","R Forearm"),Map.entry("RightLeg","R Thigh"),Map.entry("RightShin","R Calf"));
        for(String style:List.of("biped","vrm","mmd")) {
            java.util.function.Function<String,String> rename=s->{if(s==null)return null;
                if(style.equals("biped"))return "Bip001 "+names.getOrDefault(s,s);
                if(style.equals("vrm"))return "J_Bip_"+(s.startsWith("Left")?"L_"+s.substring(4):s.startsWith("Right")?"R_"+s.substring(5):"C_"+s);
                return Map.ofEntries(Map.entry("Hips","センター"),Map.entry("Spine1","下半身"),Map.entry("Chest","上半身"),Map.entry("Head","頭"),
                    Map.entry("LeftArm","左腕"),Map.entry("RightArm","右腕"),Map.entry("LeftForeArm","左ひじ"),Map.entry("RightForeArm","右ひじ"),
                    Map.entry("LeftLeg","左足"),Map.entry("RightLeg","右足"),Map.entry("LeftShin","左ひざ"),Map.entry("RightShin","右ひざ")).getOrDefault(s,s);};
            var bones=new ArrayList<RigProfile.Bone>();
            RigSemantics.PARENTS.forEach((s,parent)->bones.add(new RigProfile.Bone(rename.apply(s),rename.apply(parent),new RigProfile.Vector(0,0,0),new RigProfile.Rotation(0,0,0,1),new RigProfile.Vector(1,1,1),true)));
            var draft=new RigProfile(RigProfile.SCHEMA,"recognition-"+style,"cubic",RigProfile.structureHash("cubic",bones),bones,Map.of(),Map.of(),Map.of(),16,0,0);
            // Root has no universal MMD naming contract. Manual assignments must survive suggestion.
            if(style.equals("mmd"))draft=draft.withMapping("Move_X",List.of(rename.apply("Hips")));
            var mapped=RigProfiles.suggest(draft);mapped.requireComplete();
            for(String role:MotionClip.BONES){if(!mapped.last(role).equals(rename.apply(RigSemantics.source(role))))throw new AssertionError(style+" "+role+" mapped to "+mapped.last(role));check(true);}
            check(mapped.last("soma:LeftHand").equals(rename.apply("LeftHand")));
            check(mapped.last("soma:RightFoot").equals(rename.apply("RightFoot")));
        }
        // A single unknown bone between confident upper-arm and wrist anchors is safe to infer.
        var bones=new ArrayList<RigProfile.Bone>();
        for(String n:List.of("Hips","LeftArm","unknown_joint","LeftHand","LeftArmTwist")) {
            String parent=switch(n){case "Hips"->null;case "LeftArm"->"Hips";case "unknown_joint","LeftArmTwist"->"LeftArm";default->"unknown_joint";};
            bones.add(new RigProfile.Bone(n,parent,new RigProfile.Vector(0,0,0),new RigProfile.Rotation(0,0,0,1),new RigProfile.Vector(1,1,1),true));
        }
        var draft=new RigProfile(RigProfile.SCHEMA,"topology","cubic",RigProfile.structureHash("cubic",bones),bones,Map.of(),Map.of(),Map.of(),16,0,0);
        var mapped=RigProfiles.suggest(draft);check("unknown_joint".equals(mapped.last("left_elbow")));check(!mapped.targetBones().contains("LeftArmTwist"));
        check(RigProfiles.suggest(mapped).mapping().equals(mapped.mapping()));
    }
}
