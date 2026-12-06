package com.waitye.bbskimodo;

import com.google.gson.*;
import java.nio.file.*;
import mchorse.bbs_mod.data.types.*;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.utils.keyframes.*;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.settings.values.core.ValueGroup;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.undo.UndoManager;

/** Shared data checks, also run under the actual Fabric FormProperties mixin. */
final class RangeCurveChecks {
    static int checks;
    static void check(boolean value,String why) { checks++;if(!value)throw new AssertionError("Range curve: "+why); }
    static void same(PoseTransform a,PoseTransform b,String why) {
        check(a!=null && b!=null && a.translate.distance(b.translate)<1e-5
            && 1-Math.abs(a.createRotation().normalize().dot(b.createRotation().normalize()))<1e-6,why);
    }
    static MotionClip clip(JsonObject template,ModelForm form,FormProperties props,int start,int end) {
        JsonObject captured=new JsonObject(),source=new JsonObject();
        source.addProperty("film_id","film-A");source.addProperty("actor_id","actor-A");
        source.addProperty("start_tick",start);source.addProperty("end_tick",end);
        source.addProperty("range_sha256",MotionRange.hash(form,props,start,end));captured.add("source",source);
        JsonObject json=template.deepCopy();
        var frames=new JsonArray();
        int count=(int)Math.floor((end-start)*1.5+.5)+1;
        for(int i=0;i<count;i++)frames.add(template.getAsJsonArray("frames").get(0).deepCopy());
        for(int i=0;i<frames.size();i++) {
            var frame=frames.get(i).getAsJsonObject();frame.addProperty("tick",(end-start)*(double)i/(frames.size()-1));
            var move=frame.getAsJsonObject("bones").getAsJsonObject("Move_X").getAsJsonArray("t");
            move.set(0,new JsonPrimitive(20+i*.1));
        }
        json.add("frames",frames);
        JsonObject range=new JsonObject();
        range.addProperty("schema","bbs-kimodo-edit-range/1");range.addProperty("import_id","b".repeat(32));
        range.addProperty("project_id","c".repeat(32));range.addProperty("edit_revision",1);
        range.addProperty("duration_policy","fixed");range.addProperty("endpoint_policy","preserve-star");
        range.add("source",captured.get("source"));
        for(String name:java.util.List.of("target_range","context_range","project_range")) {
            var pair=new JsonArray();pair.add(name.equals("project_range")?0:start);pair.add(name.equals("project_range")?frames.size()-1:end);range.add(name,pair);
        }
        json.add("edit_range",range);return MotionClip.parse(json.toString());
    }
    static void run(String path,boolean production) throws Exception {
        var template=JsonParser.parseString(Files.readString(Path.of(path))).getAsJsonObject();
        var form=production ? new ModelForm() : new ModelForm() {
            @Override public BaseType toData() {
                var data=new MapType();for(var value:getAll())data.put(value.getId(),value.toData());return data;
            }
        };
        for(int mode=0;mode<5;mode++) {
            var props=new FormProperties("properties");
            for(String bone:MotionClip.BONES) {
                KeyframeChannel<PoseTransform> channel=props.getOrCreate(TrackId.bone("",bone));
                for(int tick:new int[]{0,80,120,180,240}) {
                    var pose=new PoseTransform();if(bone.equals("Move_X"))pose.translate.x=tick/60F;
                    pose.rotationMode=PoseTransform.RotationMode.QUATERNION;
                    pose.quat.rotationY(tick/200F);
                    var key=MotionWriter.importedKey(channel,tick,pose,false);
                    key.getInterpolation().setInterp(mode==0 ? Interpolations.AUTO : mode==1 ? Interpolations.BEZIER : Interpolations.LINEAR);
                    key.lx=8;key.ly=3;key.rx=9;key.ry=2;
                    if(mode==2){key.setDuration(9);key.setMotionShift(3);}
                }
                if(mode==3)channel.putLoop(new KeyframeLoop("repeat",0,80,400));
                if(mode==4)channel.putLoop(new KeyframeLoop("inside",100,160,300));
            }
            var before=new FormProperties("original");before.fromData(props.toData().copy());
            var motion=clip(template,form,props,100,160);
            var hash=motion.editRange().hash();
            form.lighting.set(.8F);
            MotionRange.verify(form,props,"film-A","actor-A",motion.editRange());
            check(hash.equals(MotionRange.hash(form,props,100,160)),"unrelated base field");
            KeyframeChannel<PoseTransform> old=props.get(TrackId.bone("","head"));
            old.get(1).lx+=.25F;
            if(mode!=1)check(hash.equals(MotionRange.hash(form,props,100,160)),"non-effective handle change");
            old.get(1).lx-=.25F;
            old.get(2).getValue().quat.rotationX(.9F);
            try {MotionRange.verify(form,props,"film-A","actor-A",motion.editRange());throw new AssertionError("Changed pose accepted");}
            catch(IllegalArgumentException expected){checks++;}
            MotionRange.verify(form,props,"film-A","actor-A",motion.editRange(),true);checks++;
            for(String[] identity:new String[][]{{"other-film","actor-A"},{"film-A","other-actor"}}) {
                try {MotionRange.verify(form,props,identity[0],identity[1],motion.editRange(),true);throw new AssertionError("Wrong source accepted");}
                catch(IllegalArgumentException expected){checks++;}
            }
            old.get(2).getValue().quat.rotationY(120/200F);
            var prepared=MotionWriter.prepare(props,motion,100,BakeSettings.ORIGINAL,new ImportSettings(true,0,true),form);
            for(String bone:MotionClip.BONES) {
                KeyframeChannel<PoseTransform> original=before.get(TrackId.bone("",bone)),patched=prepared.get(TrackId.bone("",bone));
                check(patched instanceof RangeChannel,"complex curve uses local evaluator");
                var restored=new RangeChannel<PoseTransform>(patched.getId(),KeyframeFactories.POSE_TRANSFORM);restored.fromData(patched.toData().copy());
                for(float tick=0;tick<=410;tick+=.5F)if(tick<=100 || tick>=160){same(original.interpolate(tick),patched.interpolate(tick),"exterior "+mode+" @"+tick);same(original.interpolate(tick),restored.interpolate(tick),"restored exterior");}
                same(patched.interpolate(130),restored.interpolate(130),"interior restoration");
                if(bone.equals("Move_X"))check(patched.interpolate(130).translate.x>20,"generated interior");
                var twice=new RangeChannel<PoseTransform>(patched.getId(),KeyframeFactories.POSE_TRANSFORM);
                twice.fromData(restored.toData().copy());twice.protect(restored,170,200);
                for(float tick:new float[]{40,110,150,160,240,350})same(restored.interpolate(tick),twice.interpolate(tick),"nested splice exterior");
                var shifted=new RangeChannel<PoseTransform>(patched.getId(),KeyframeFactories.POSE_TRANSFORM);shifted.copyKeyframes(restored);shifted.moveX(10);
                for(float tick:new float[]{40,110,130,160,240})same(restored.interpolate(tick),shifted.interpolate(tick+10),"copy and move");
                shifted.removeAll();check(shifted.interpolate(40)==null,"cleared track has no hidden pose");
                shifted.fromData(restored.toData().copy());
                while(!shifted.isEmpty())shifted.remove(shifted.getKeyframes().size()-1);
                check(!shifted.toData().asMap().has("kimodo_range_curve"),"delete last key drops evaluator");
                MotionWriter.importedKey(shifted,0,new PoseTransform(),false);
                same(new PoseTransform(),shifted.interpolate(40),"new key cannot revive deleted motion");
                if(bone.equals("Move_X")) {
                    var mutable=new RangeChannel<PoseTransform>(patched.getId(),KeyframeFactories.POSE_TRANSFORM);mutable.fromData(restored.toData().copy());
                    mutable.get(0).getValue().translate.y+=2;
                    check(mutable.interpolate(0).translate.y==2,"in-place exterior edit stays editable");
                    var outside=(PoseTransform)mutable.interpolate(79).copy();
                    for(var key:mutable.getKeyframes())if(key.getTick()>100 && key.getTick()<160)key.getValue().translate.y+=7;
                    same(outside,mutable.interpolate(79),"interior edit cannot reshape exterior");
                    check(mutable.interpolate(130).translate.y>6,"interior edit effective");
                }
            }
            if(production) {
                var data=prepared.toData().copy();var reopened=new FormProperties("reopened");reopened.fromData(data.copy());
                KeyframeChannel<PoseTransform> channel=reopened.get(TrackId.bone("","Move_X"));
                check(channel instanceof RangeChannel,"FormProperties load retains evaluator");
                KeyframeChannel<PoseTransform> expected=before.get(TrackId.bone("","Move_X"));
                same(expected.interpolate(79),channel.interpolate(79),"film reopen exterior");
                ValueGroup root=new ValueGroup("film");root.add(props);UndoManager<ValueGroup> history=new UndoManager<>();BaseType[] cache={null};
                props.preCallback((v,f)->cache[0]=props.toData().copy());
                props.postCallback((v,f)->history.pushUndo(new ValueChangeUndo(props.getPath(),cache[0],props.toData()).noMerging()));
                MotionWriter.commit(props,motion,100,BakeSettings.ORIGINAL,new ImportSettings(true,0,true),form);
                check(history.getTotalUndos()==1 && history.undo(root),"single undo");
                check(before.toData().equals(props.toData()),"undo exact data");check(history.redo(root),"redo");
                channel=props.get(TrackId.bone("","Move_X"));same(expected.interpolate(79),channel.interpolate(79),"redo evaluator");
            }
        }
        System.out.println("BBS_KIMODO_RANGE_CURVES_OK "+checks+" production="+production);
    }
}
