package com.waitye.bbskimodo;

import java.util.*;
import com.google.gson.*;
import org.joml.Vector3f;

/** SOMA source joints are optional; the original twelve roles remain a compatible minimum. */
final class RigSemantics {
    static final Map<String,String> SOURCE=Map.ofEntries(Map.entry("Move_X","Hips"),Map.entry("torso_lower","Spine1"),
        Map.entry("torso","Chest"),Map.entry("head","Head"),Map.entry("left_arm","LeftArm"),Map.entry("left_elbow","LeftForeArm"),
        Map.entry("right_arm","RightArm"),Map.entry("right_elbow","RightForeArm"),Map.entry("left_leg","LeftLeg"),
        Map.entry("left_knee","LeftShin"),Map.entry("right_leg","RightLeg"),Map.entry("right_knee","RightShin"));
    static final Map<String,String> PARENTS=new LinkedHashMap<>();
    static final Map<String,Vector3f> REST=new LinkedHashMap<>();
    static final List<String> ROLES;
    static {
        try(var input=RigSemantics.class.getResourceAsStream("/assets/bbs-kimodo/soma77_fk_reference.json")) {
            if(input==null)throw new IllegalStateException("Missing SOMA77 reference");
            var json=JsonParser.parseReader(new java.io.InputStreamReader(input,java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            var names=json.getAsJsonArray("names");var parents=json.getAsJsonArray("parents");var positions=json.getAsJsonArray("neutral_joints");
            var roles=new ArrayList<>(List.of("Move_X","torso_lower","torso","head","left_arm","left_elbow","right_arm","right_elbow","left_leg","left_knee","right_leg","right_knee"));
            for(int i=0;i<names.size();i++) {String name=names.get(i).getAsString();var v=positions.get(i).getAsJsonArray();
                PARENTS.put(name,parents.get(i).isJsonNull()?null:parents.get(i).getAsString());
                REST.put(name,new Vector3f(-v.get(0).getAsFloat(),v.get(1).getAsFloat(),-v.get(2).getAsFloat()));
                if(!SOURCE.containsValue(name))roles.add("soma:"+name);
            }ROLES=List.copyOf(roles);
        }catch(java.io.IOException e){throw new ExceptionInInitializerError(e);}
    }
    static boolean valid(String role){return ROLES.contains(role);}
    static String source(String role){return SOURCE.getOrDefault(role,role.startsWith("soma:")?role.substring(5):role);}
    static String parentRole(String role){String parent=PARENTS.get(source(role));if(parent==null)return null;return SOURCE.entrySet().stream().filter(e->e.getValue().equals(parent)).map(Map.Entry::getKey).findFirst().orElse("soma:"+parent);}
    static String owner(String role){String source=source(role);if(MotionClip.BONES.contains(role))return role;
        if(source.startsWith("LeftHand"))return "left_elbow";if(source.startsWith("RightHand"))return "right_elbow";
        if(source.startsWith("LeftShoulder"))return "left_arm";if(source.startsWith("RightShoulder"))return "right_arm";
        if(source.startsWith("LeftFoot")||source.startsWith("LeftToe"))return "left_knee";
        if(source.startsWith("RightFoot")||source.startsWith("RightToe"))return "right_knee";
        if(source.startsWith("Spine"))return "torso_lower";if(source.equals("Chest"))return "torso";return "head";
    }
    static String label(String role){String translated=Map.ofEntries(Map.entry("Move_X","根运动"),Map.entry("torso_lower","下躯干"),Map.entry("torso","胸部"),Map.entry("head","头部"),
        Map.entry("left_arm","左上臂"),Map.entry("left_elbow","左前臂"),Map.entry("right_arm","右上臂"),Map.entry("right_elbow","右前臂"),
        Map.entry("left_leg","左大腿"),Map.entry("left_knee","左小腿"),Map.entry("right_leg","右大腿"),Map.entry("right_knee","右小腿")).get(role);
        return translated==null?"扩展 · "+source(role):(role.equals("Move_X")?"必需 · ":"可选 · ")+translated;
    }
    static boolean major(String role){String s=source(role);return !s.contains("HandThumb")&&!s.contains("HandIndex")&&!s.contains("HandMiddle")&&!s.contains("HandRing")&&!s.contains("HandPinky")&&!s.contains("End")&&!s.contains("Eye")&&!s.equals("Jaw");}
}
