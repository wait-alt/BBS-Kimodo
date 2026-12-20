package com.waitye.bbskimodo;

import com.google.gson.JsonParser;
import com.google.gson.JsonObject;
import java.nio.file.*;
import java.util.*;
import mchorse.bbs_mod.BBSMod;
import mchorse.bbs_mod.BBSModClient;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.resources.Link;
import mchorse.bbs_mod.cubic.data.model.Model;

/** Independent user profiles; adopted motion always carries its own immutable profile snapshot. */
public final class RigProfiles {
    private static final String MODEL_PROFILE="kimodo-rig-profile.json";
    private static final Map<String,Optional<RigProfile>> CACHE=new LinkedHashMap<>(32,.75F,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,Optional<RigProfile>> e){return size()>128;}
    };
    static Path directory(){return net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("bbs-kimodo/rig-profiles");}
    private static Path legacyPath(String model){return directory().resolve(RigProfile.sha(model)+".json");}
    private static Path modelDirectory(String model){
        if(model==null||model.isBlank()||model.length()>1024)return null;
        try{
            Path key=Path.of(model.replace('/',java.io.File.separatorChar));
            if(key.isAbsolute()||key.getNameCount()==0)return null;
            for(Path part:key)if(part.toString().isBlank()||part.toString().equals(".")||part.toString().equals(".."))return null;
            var folder=BBSMod.getProvider().getFile(Link.assets("models/"+model));
            if(folder==null||!folder.isDirectory())return null;
            return folder.toPath().toAbsolutePath().normalize();
        }catch(RuntimeException invalidPath){return null;}
    }
    private static Path modelProfilePath(String model){var folder=modelDirectory(model);return folder==null?null:folder.resolve(MODEL_PROFILE);}
    static Path path(String model){var modelPath=modelProfilePath(model);return modelPath==null?legacyPath(model):modelPath;}
    static synchronized RigProfile read(String model) {
        if(model==null||model.isBlank())return null;
        var cached=CACHE.get(model);if(cached!=null)return cached.orElse(null);
        var loaded=readDisk(model);CACHE.put(model,Optional.ofNullable(loaded));return loaded;
    }
    static synchronized void invalidate(String model){CACHE.remove(model);}
    private static RigProfile readDisk(String model) {
        var modelPath=modelProfilePath(model);
        var path=modelPath!=null&&Files.isRegularFile(modelPath)?modelPath:legacyPath(model);
        if(!Files.isRegularFile(path))return null;
        try{
            if(Files.size(path)>2*1024*1024)throw new IllegalArgumentException("Profile 超过 2 MiB");
            var profile=RigProfile.parse(JsonParser.parseString(Files.readString(path)).getAsJsonObject());
            if(modelPath!=null&&path.equals(modelPath))return profile.forModel(model);
            if(!profile.model().equals(model))throw new IllegalArgumentException("Profile 绑定的模型 ID 不匹配");
            return profile;
        }
        catch(java.io.IOException e){throw new IllegalArgumentException("无法读取骨架适配",e);}
    }
    static void save(RigProfile profile) {
        profile.requireComplete();var instance=BBSModClient.getModels().getModel(profile.model());
        if(instance==null)throw new IllegalArgumentException("模型未加载");RigModelAdapter.verify(profile,profile.model(),instance.model);
        Path destination=path(profile.model());Path parent=destination.getParent();
        try{Files.createDirectories(parent);Path temp=Files.createTempFile(parent,"profile-",".tmp");
            try{Files.writeString(temp,profile.toJson().toString());try{Files.move(temp,destination,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException e){Files.move(temp,destination,StandardCopyOption.REPLACE_EXISTING);}}
            finally{Files.deleteIfExists(temp);}
        }catch(java.io.IOException e){throw new IllegalArgumentException("无法保存骨架适配",e);}
        invalidate(profile.model());
    }
    static RigProfile resolve(ModelForm form) {
        var instance=BBSModClient.getModels().getModel(form.model.get());if(instance==null||instance.model==null)throw new IllegalArgumentException("模型未加载");
        var profile=read(form.model.get());
        if(profile!=null){RigModelAdapter.verify(profile,form.model.get(),instance.model);return profile;}
        if(instance.model instanceof Model cubic)try{KimodoControls.validateBind(cubic,MotionClip.baseline());return null;}catch(IllegalArgumentException ignored){}
        throw new IllegalArgumentException("请先在 Kimodo 骨架适配器中映射并保存此模型");
    }
    static Set<String> bones(ModelForm form){var p=resolve(form);return p==null?MotionClip.BONES:p.targetBones();}
    static String root(ModelForm form){var p=resolve(form);return p==null?"Move_X":p.root();}
    static String hash(ModelForm form){var p=resolve(form);return p==null?CandidateBatch.embeddedProfileHash():p.hash();}
    /**
     * The model never receives arbitrary BBS bones.  This immutable contract
     * tells the Bridge which target calibration will consume its canonical
     * output, so an otherwise valid candidate cannot cross actor profiles.
     */
    static JsonObject targetProfileContract(ModelForm form) {
        /* Capture is also used by legacy/offline samplers before the panel's
         * model preflight.  A missing saved profile therefore means the same
         * strict embedded Star contract as before; an existing custom profile
         * is resolved here to reject stale structure before it reaches Bridge. */
        var configured=configured(form);var profile=configured==null?null:resolve(form);var result=new JsonObject();
        result.addProperty("schema","bbs-kimodo-target-profile/1");
        result.addProperty("profile_sha256",profile==null?CandidateBatch.embeddedProfileHash():profile.hash());
        result.addProperty("backend",profile==null?"star-cubic":profile.backend());
        result.addProperty("mode","canonical-retarget");
        return result;
    }
    static RigProfile configured(ModelForm form){return read(form.model.get());}
    public static Set<String> channels(ModelForm form){var p=configured(form);return p==null?MotionClip.BONES:p.targetBones();}
    public static Set<String> groupChannels(ModelForm form,Set<String> semantics){var p=configured(form);return p==null?semantics:p.groupBones(semantics);}
    static String rootName(ModelForm form){var p=configured(form);return p==null?"Move_X":p.root();}
    static Set<String> sampledBones(ModelForm form){var p=configured(form);return p==null?MotionClip.BONES:p.sampledBones();}
    static org.joml.Quaternionf rotation(RigProfile profile,String bone,mchorse.bbs_mod.utils.pose.PoseTransform pose) {
        boolean degrees=profile==null||profile.skeleton().stream().filter(b->b.name().equals(bone)).findFirst().orElseThrow().degrees();
        return degrees||pose.rotationMode==mchorse.bbs_mod.utils.pose.Transform.RotationMode.QUATERNION?pose.createRotation():mchorse.bbs_mod.utils.joml.Matrices.toLocalRotationZYXRadians(pose.rotate);
    }
    static void validateClip(ModelForm form,MotionClip clip) {
        var instance=BBSModClient.getModels().getModel(form.model.get());if(instance==null)throw new IllegalArgumentException("模型未加载");
        if(clip.profile()!=null)RigModelAdapter.verify(clip.profile(),form.model.get(),instance.model);
        else if(instance.model instanceof Model cubic)KimodoControls.validateBind(cubic,clip.bind());
        else throw new IllegalArgumentException("Star 动作需要先明确重定向到目标 profile");
    }
    static MotionClip target(ModelForm form,MotionClip clip) {
        if(clip.profile()!=null){validateClip(form,clip);return clip;}
        var p=resolve(form);return p==null?clip:retarget(p,clip);
    }
    static MotionClip retarget(RigProfile p,MotionClip clip) {
        if(clip.profile()!=null)throw new IllegalArgumentException("动作已绑定目标骨架");p.requireComplete();
        var bind=new LinkedHashMap<String,MotionClip.Bind>();for(var b:p.skeleton())bind.put(b.name(),new MotionClip.Bind(b.parent(),new float[]{b.pivot().x(),b.pivot().y(),b.pivot().z()},new float[]{0,0,0}));
        return new MotionClip(Map.copyOf(bind),clip.frames().stream().map(f->new MotionClip.Frame(f.tick(),RigRetarget.forward(p,f.bones(),Map.of(),f.soma()))).toList(),
            clip.source(),clip.sourceHash(),clip.continuation(),clip.editRange(),clip.fullBodyKeyTicks(),p);
    }
    static MotionClip targetSource(ModelForm form,mchorse.bbs_mod.film.replays.FormProperties source,MotionClip clip,double start) {
        return targetSource(form,source,clip,start,null);
    }
    static MotionClip targetSource(mchorse.bbs_mod.film.replays.Replay replay,MotionClip clip,double start) {
        return targetSource((ModelForm)replay.form.get(),replay.properties,clip,start,replay);
    }
    private static MotionClip targetSource(ModelForm form,mchorse.bbs_mod.film.replays.FormProperties source,MotionClip clip,double start,mchorse.bbs_mod.film.replays.Replay replay) {
        if(clip.profile()!=null){validateClip(form,clip);return clip;}
        var p=resolve(form);
        float[] ticks=new float[clip.frames().size()];for(int i=0;i<ticks.length;i++)ticks[i]=(float)(start+(clip.continuation()==null?clip.frames().get(i).tick():0));
        var context=MotionContinuation.sampleTarget(form,source,ticks);var frames=new ArrayList<MotionClip.Frame>();
        var rootTicks=replay==null?List.<Double>of():KimodoTimelineOverlay.rootKeyTimes(replay);
        for(int i=0;i<ticks.length;i++) {
            var frame=clip.frames().get(i);var values=new LinkedHashMap<>(p==null?frame.bones():RigRetarget.forward(p,frame.bones(),context.get(i),frame.soma()));
            String rootBone=p==null?"Move_X":p.root();
            // Inference generates rotations and the root trajectory. Keep BBS
            // limb offsets and scale curves in target space, including Star rigs.
            for(String bone:values.keySet()) {
                var generated=values.get(bone);var authored=context.get(i).get(bone);
                if(authored!=null)values.put(bone,new MotionClip.Value(generated.q(),bone.equals(rootBone)?generated.t():authored.t(),authored.s()));
            }
            // Target authored values survive exactly; inverse retargeting is only an inference condition.
            if(clip.fullBodyKeyTicks().stream().anyMatch(t->Math.abs(t-frame.tick())<.0001F))for(String bone:values.keySet())values.put(bone,context.get(i).get(bone));
            if(replay!=null && rootTicks.stream().anyMatch(t->Math.abs(t-(start+frame.tick()))<.0001)) {
                var root=KimodoRootNodes.sample(replay,ticks[i]);if(root!=null){var old=values.get(rootBone);values.put(rootBone,new MotionClip.Value(old.q(),new float[]{root.translate.x,old.t()[1],root.translate.z},old.s()));}
            }
            frames.add(new MotionClip.Frame(frame.tick(),Map.copyOf(values),p==null?frame.soma():Map.of()));
        }
        var target=p==null?clip:retarget(p,new MotionClip(clip.bind(),List.of(),clip.source()));
        return new MotionClip(target.bind(),List.copyOf(frames),clip.source(),clip.sourceHash(),clip.continuation(),clip.editRange(),clip.fullBodyKeyTicks(),p);
    }
    /** Suggestions are drafts. Missing/ambiguous roles stay unassigned until the user confirms them. */
    static RigProfile suggest(RigProfile p) {
        Map<String,List<String>> aliases=Map.ofEntries(
            Map.entry("Move_X",List.of("movex","hips","pelvis","root")),Map.entry("torso_lower",List.of("torsolower","spine","spine1","waist","lowerbody")),
            Map.entry("torso",List.of("torso","chest","upperchest","upperbody2","upperbody","spine3","spine2")),Map.entry("head",List.of("head")),
            Map.entry("left_arm",List.of("leftarm","upperarml","armleft","leftupperarm")),Map.entry("left_elbow",List.of("leftelbow","leftlowerarm","lowerarml","forearml","leftforearm")),
            Map.entry("right_arm",List.of("rightarm","upperarmr","armright","rightupperarm")),Map.entry("right_elbow",List.of("rightelbow","rightlowerarm","lowerarmr","forearmr","rightforearm")),
            Map.entry("left_leg",List.of("leftupleg","leftthigh","leftupperleg","thighl","uplegl","leftleg")),Map.entry("left_knee",List.of("leftknee","leftshin","leftlowerleg","shinl","legl")),
            Map.entry("right_leg",List.of("rightupleg","rightthigh","rightupperleg","thighr","uplegr","rightleg")),Map.entry("right_knee",List.of("rightknee","rightshin","rightlowerleg","shinr","legr")));
        var result=p;var used=new HashSet<String>(p.targetBones());used.addAll(p.helpers().keySet());
        for(String role:RigSemantics.ROLES) {
            if(p.mapping().containsKey(role))continue;
            var candidates=new ArrayList<>(aliases.getOrDefault(role,List.of()));
            if(role.equals("Move_X"))candidates.add(0,"moveik");
            String source=normalize(RigSemantics.source(role));candidates.add(source);
            candidates.addAll(supplementalAliases(role));
            if(role.equals("left_knee"))candidates.add("leftleg");if(role.equals("right_knee"))candidates.add("rightleg");
            for(String alias:candidates) {
                var matches=p.skeleton().stream().filter(b->!used.contains(b.name())&&!auxiliaryName(b.name())&&normalize(b.name()).equals(normalize(alias))).map(RigProfile.Bone::name).toList();
                if(matches.size()==1) {
                    String parentRole=RigSemantics.parentRole(role),parent=null;
                    while(parentRole!=null){parent=result.last(parentRole);if(parent!=null)break;parentRole=RigSemantics.parentRole(parentRole);}
                    if(parent!=null&&!RigProfile.ancestor(p.skeleton(),parent,matches.get(0)))continue;
                    if(!consistentChildren(result,role,matches.get(0)))continue;
                    result=result.withMapping(role,matches);used.addAll(matches);break;
                }
            }
        }
        // Missing joints between two confident anchors can be inferred from the
        // actual chain. Ambiguous multi-bone paths remain manual; never pick a twist.
        for(int pass=0;pass<3;pass++)for(var triple:List.of(
            List.of("Move_X","torso_lower","torso"),List.of("torso_lower","torso","head"),
            List.of("left_arm","left_elbow","soma:LeftHand"),List.of("right_arm","right_elbow","soma:RightHand"),
            List.of("left_leg","left_knee","soma:LeftFoot"),List.of("right_leg","right_knee","soma:RightFoot"),
            List.of("torso","soma:LeftShoulder","left_arm"),List.of("torso","soma:RightShoulder","right_arm"))) {
            String role=triple.get(1),a=result.last(triple.get(0)),b=result.last(triple.get(2));
            if(result.last(role)!=null||a==null||b==null)continue;
            var possible=p.skeleton().stream().filter(n->!used.contains(n.name())&&!auxiliaryName(n.name())
                &&RigProfile.ancestor(p.skeleton(),a,n.name())&&RigProfile.ancestor(p.skeleton(),n.name(),b)).map(RigProfile.Bone::name).toList();
            if(possible.size()==1&&consistentChildren(result,role,possible.get(0))){result=result.withMapping(role,possible);used.addAll(possible);}
        }
        return result;
    }
    private static boolean consistentChildren(RigProfile p,String role,String bone) {
        for(var entry:p.mapping().entrySet()) {
            String parent=RigSemantics.parentRole(entry.getKey());
            while(parent!=null&&!p.mapping().containsKey(parent)&&!parent.equals(role))parent=RigSemantics.parentRole(parent);
            if(role.equals(parent)&&!RigProfile.ancestor(p.skeleton(),bone,entry.getValue().get(0)))return false;
        }return true;
    }
    private static boolean auxiliaryName(String name){return name.toLowerCase(Locale.ROOT).matches(".*(twist|helper|control|controller|pole|ik[_ .:]|[_ .:]ik|armor|cloth|hair|end$|nub$).*");}
    private static List<String> supplementalAliases(String role) {
        var names=new ArrayList<String>();String source=RigSemantics.source(role),side=source.startsWith("Left")?"left":source.startsWith("Right")?"right":"";
        if(!side.isEmpty()) {
            String part=source.substring(side.equals("left")?4:5);
            for(String alias:switch(part) {
                case "Arm"->List.of("upperarm","arm");case "ForeArm"->List.of("forearm","lowerarm","elbow");
                case "Leg"->List.of("thigh","upperleg","upleg");case "Shin"->List.of("calf","lowerleg","knee");
                case "Shoulder"->List.of("clavicle","collar","shoulder");case "Hand"->List.of("hand","wrist");
                case "Foot"->List.of("foot","ankle");case "ToeBase"->List.of("toe","toes","toebase");default->List.<String>of();
            })names.add(side+alias);
            if(part.startsWith("Hand")) {
                String finger=part.substring(4).toLowerCase(Locale.ROOT);
                names.add(side+finger);names.add(side+finger.replace("pinky","little"));
                names.add(side+finger.replace("pinky","little").replace("1","proximal").replace("2","intermediate").replace("3","distal"));
            }
        }
        if(source.equals("Neck1"))names.add("neck");
        return names;
    }
    private static String normalize(String value) {
        String name=value.toLowerCase(Locale.ROOT).replaceFirst("^.*[|:]","")
            .replace("左","left").replace("右","right").replace("上半身","upperbody").replace("下半身","lowerbody")
            .replace("ひじ","elbow").replace("肘","elbow").replace("ひざ","knee").replace("膝","knee")
            .replace("足首","ankle").replace("手首","wrist").replace("肩","shoulder").replace("腕","arm")
            .replace("頭","head").replace("头","head").replace("首","neck").replace("足","thigh")
            .replaceFirst("^mixamorig[0-9]*:?","").replaceFirst("^armature[|:]","")
            .replaceFirst("^(bip[0-9]*[ _.:]|def[-_]|j_bip_c_)","")
            .replaceFirst("^j_bip_l_","left").replaceFirst("^j_bip_r_","right");
        name=name.replaceFirst("^l[._ -]","left").replaceFirst("^r[._ -]","right")
            .replaceAll("[._ -]l$","left").replaceAll("[._ -]r$","right");
        name=name.replaceAll("([a-z])0+([1-9])","$1$2").replaceAll("([._])0+([1-9])","$1$2");
        name=name.replaceAll("[^a-z0-9]","");
        if(name.endsWith("left"))name="left"+name.substring(0,name.length()-4);else if(name.endsWith("right"))name="right"+name.substring(0,name.length()-5);
        return name;
    }
}
