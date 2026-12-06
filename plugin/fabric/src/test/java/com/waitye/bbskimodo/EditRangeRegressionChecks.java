package com.waitye.bbskimodo;

import com.google.gson.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.forms.forms.ModelForm;
import mchorse.bbs_mod.settings.values.core.ValueGroup;
import mchorse.bbs_mod.utils.pose.PoseTransform;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.factories.KeyframeFactories;
import mchorse.bbs_mod.utils.interps.Interpolations;
import mchorse.bbs_mod.ui.film.utils.undo.ValueChangeUndo;
import mchorse.bbs_mod.utils.undo.UndoManager;
import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.data.storage.DataStorage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

final class EditRangeRegressionChecks {
    static int checks;
    static void check(boolean pass,String message) {checks++;if(!pass)throw new AssertionError("Edit range "+checks+": "+message);}
    static void reject(Runnable runnable,String message) {
        try {runnable.run();throw new AssertionError("Accepted "+message);}catch(IllegalArgumentException expected){checks++;}
    }
    record Actor(ModelForm form, FormProperties properties, String id) {}
    static String hash(Actor a,int start,int end) {return MotionRange.hash(a.form,a.properties,start,end);}
    static void verify(Actor a,String film,MotionClip.EditRange range) {MotionRange.verify(a.form,a.properties,film,a.id,range);}
    static Actor fixture() {
        // Form.toData needs Minecraft's form registry. Serialize the real value
        // fields in this data-only fixture; production uses ordinary ModelForm.
        ModelForm form=new ModelForm() {
            @Override public BaseType toData() {
                var data=new mchorse.bbs_mod.data.types.MapType();
                for(var value:getAll()) data.put(value.getId(),value.toData());
                return data;
            }
        };
        Actor actor=new Actor(form,new FormProperties("properties"),"actor-A");
        for (String bone:MotionClip.BONES) {
            KeyframeChannel<PoseTransform> channel=actor.properties.getOrCreate(TrackId.bone("",bone));
            for(int tick:new int[]{0,100,130,160,250}) {
                PoseTransform pose=new PoseTransform();
                if(bone.equals("Move_X")) pose.translate.x=tick/100F;
                if(bone.equals("left_elbow")) pose.rotate.x=tick/30F;
                var key=channel.get(channel.insert(tick,pose));key.getInterpolation().setInterp(Interpolations.LINEAR);
                key.lx=3;key.ry=5;
            }
        }
        actor.properties.register(TrackId.property("","lighting"),KeyframeFactories.FLOAT).insertInheriting(0,.7F);
        return actor;
    }
    static MotionClip clip(JsonObject template,Actor actor,int end) {
        JsonObject data=template.deepCopy();JsonArray frames=new JsonArray();
        int count=(int)Math.floor((end-100)*1.5+.5)+1;
        for(int i=0;i<count;i++) {
            JsonObject frame=new JsonObject();frame.addProperty("tick",(end-100)*(double)i/(count-1));
            JsonObject bones=new JsonObject();
            for(String bone:MotionClip.BONES) {
                JsonObject value=new JsonObject();JsonArray q=new JsonArray(),t=new JsonArray();
                for(float v:new float[]{0,0,0,1})q.add(v);
                for(float v:new float[]{bone.equals("Move_X") ? 2F+i/100F : 0,0,0})t.add(v);
                value.add("q",q);value.add("t",t);bones.add(bone,value);
            }
            frame.add("bones",bones);frames.add(frame);
        }
        data.add("frames",frames);
        JsonObject range=new JsonObject();range.addProperty("schema","bbs-kimodo-edit-range/1");
        range.addProperty("import_id","b".repeat(32));range.addProperty("project_id","c".repeat(32));
        range.addProperty("edit_revision",1);range.addProperty("duration_policy","fixed");range.addProperty("endpoint_policy","preserve-star");
        JsonObject source=new JsonObject();source.addProperty("film_id","film-A");source.addProperty("actor_id",actor.id);
        source.addProperty("start_tick",100);source.addProperty("end_tick",end);source.addProperty("range_sha256",hash(actor,100,end));
        range.add("source",source);
        for(String name:List.of("target_range","context_range","project_range")) {
            JsonArray pair=new JsonArray();pair.add(name.equals("project_range") ? 30 : 100);pair.add(name.equals("project_range") ? 30+count-1 : end);range.add(name,pair);
        }
        data.add("edit_range",range);
        return MotionClip.parse(data.toString());
    }
    static void run(String path) throws Exception {
        var template=JsonParser.parseString(Files.readString(Path.of(path))).getAsJsonObject();
        Actor actor=fixture();ModelForm form=actor.form;
        var clip=clip(template,actor,160);
        verify(actor,"film-A",clip.editRange());checks++;
        reject(()->verify(actor,"film-other",clip.editRange()),"film identity");
        reject(()->verify(new Actor(actor.form,actor.properties,"actor-other"),"film-A",clip.editRange()),"actor identity");
        KeyframeChannel<Float> lighting=actor.properties.get(TrackId.property("","lighting"));lighting.get(0).setValue(.2F);
        verify(actor,"film-A",clip.editRange());checks++;
        KeyframeChannel<PoseTransform> head=actor.properties.get(TrackId.bone("","head"));
        head.get(0).getValue().rotate.y=4;
        verify(actor,"film-A",clip.editRange());checks++;
        head.get(2).getValue().rotate.y=3;
        reject(()->verify(actor,"film-A",clip.editRange()),"modified source range");
        head.get(2).getValue().rotate.y=0;
        for (int end:new int[]{160,111}) {
            var current=fixture();var result=clip(template,current,end);var source=current.properties;
            BaseType before=source.toData().copy();
            var preview=new MotionPreview(source,result,100,BakeSettings.ORIGINAL,new ImportSettings(true,0,true),form);
            check(before.equals(source.toData()),"preview detached");
            check(preview.begin()==-5 && preview.end()==end-100+5,"preview includes surrounding context");
            ValueGroup root=new ValueGroup("film");root.add(source);UndoManager<ValueGroup> history=new UndoManager<>();BaseType[] cache={null};
            source.preCallback((v,f)->cache[0]=source.toData().copy());
            source.postCallback((v,f)->history.pushUndo(new ValueChangeUndo(source.getPath(),cache[0],source.toData()).noMerging()));
            MotionWriter.commit(source,result,100,BakeSettings.ORIGINAL,new ImportSettings(true,0,true),form);
            BaseType after=source.toData().copy();
            check(history.getTotalUndos()==1,"one transaction");
            check(history.undo(root)&&before.equals(source.toData()),"one undo restores all");
            check(history.redo(root)&&after.equals(source.toData()),"redo");
            var original=new FormProperties("original");original.fromData(before.copy());
            for(String bone:MotionClip.BONES) {
                KeyframeChannel<PoseTransform> a=original.get(TrackId.bone("",bone)),b=source.get(TrackId.bone("",bone));
                for(float tick=0;tick<=300;tick+=.25F) if(tick<=100 || tick>=end) {
                    var av=a.interpolate(tick);var bv=b.interpolate(tick);
                    check(av.translate.distance(bv.translate)<.00001 && 1-Math.abs(av.createRotation().normalize().dot(bv.createRotation().normalize()))<.000001,"outside pose @ "+tick);
                }
                for(var key:a.getKeyframes()) if(key.getTick()<100 || key.getTick()>end) {
                    var stored=b.getKeyframes().stream().filter(k->k.getTick()==key.getTick()).findFirst().orElseThrow();
                    check(key.toData().equals(stored.toData()),"exterior key metadata");
                }
                check(b.getKeyframes().stream().anyMatch(k->k.getTick()==end),"exact final integer tick");
            }
            check(original.get(TrackId.property("","lighting")).toData().equals(source.get(TrackId.property("","lighting")).toData()),"unrelated channel retained");
            var bytes=new ByteArrayOutputStream();DataStorage.writeToStream(bytes,after);
            var reopened=new FormProperties("reopened");reopened.fromData(DataStorage.readFromStream(new ByteArrayInputStream(bytes.toByteArray())));
            check(after.equals(reopened.toData()),"save/reopen serialization");
            reject(()->MotionWriter.commit(source,result,101,BakeSettings.ORIGINAL,new ImportSettings(true,0,true),form),"moved range");
        }
        System.out.println("BBS_KIMODO_EDIT_RANGE_OK "+checks);
    }
}
