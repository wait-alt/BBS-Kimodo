package com.waitye.bbskimodo;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import mchorse.bbs_mod.film.replays.FormProperties;
import mchorse.bbs_mod.film.replays.tracks.TrackId;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.KeyframeStyle;
import mchorse.bbs_mod.utils.keyframes.KeyframeShape;
import mchorse.bbs_mod.utils.colors.Color;
import mchorse.bbs_mod.utils.pose.PoseTransform;

final class FullBodyStyleChecks {
    static int checks;
    static void check(boolean value,String why) {checks++;if(!value)throw new AssertionError(why);}
    static void run(String path) throws Exception {
        var template=JsonParser.parseString(Files.readString(Path.of(path))).getAsJsonObject();
        var actor=EditRangeRegressionChecks.fixture();
        var bound=EditRangeRegressionChecks.clip(template,actor,160);
        var clip=new MotionClip(bound.bind(),bound.frames(),bound.source(),bound.sourceHash(),null,bound.editRange(),List.of(0F,20F,20F+2F/3F,30F,60F));
        var imported=KimodoSettings.style();
        var original=KimodoSettings.style();original.setShape(KeyframeShape.CIRCLE);original.setColor(Color.rgb(0x12ab34));original.setFilled(false);
        for(String bone:MotionClip.BONES) {
            KeyframeChannel<PoseTransform> channel=actor.properties().get(TrackId.bone("",bone));
            channel.get(2).setStyle(original.copy());
        }
        for(boolean follow:new boolean[]{true,false}) for(float interval:new float[]{1,7,20}) {
            var effective=clip.forTarget(follow);int start=follow ? 100 : 200;
            check((effective.editRange()!=null)==follow,"follow switch detaches only target binding");
            check(effective.fullBodyKeyTicks().equals(clip.fullBodyKeyTicks()),"detached results retain all authored times");
            var settings=new BakeSettings(interval,false,false);
            var baked=settings.frames(effective);
            for(float time:clip.fullBodyKeyTicks()) check(baked.stream().anyMatch(f->Math.abs(f.tick()-time)<.0001F),"bake must retain authored times");
            check(baked.size()<clip.frames().size(),"range baking honors coarse interval");
            FormProperties[] results=new FormProperties[2];
            for(int mode=0;mode<2;mode++) {
                var options=new ImportSettings(follow,0,follow,mode==1);
                results[mode]=MotionWriter.prepare(actor.properties(),effective,start,settings,options,actor.form());
                for(String bone:MotionClip.BONES) {
                    KeyframeChannel<PoseTransform> channel=results[mode].get(TrackId.bone("",bone));
                    for(float time:clip.fullBodyKeyTicks()) {
                        var key=channel.getKeyframes().stream().filter(k->Math.abs(k.getTick()-(start+time))<.0001F).findFirst().orElseThrow();
                        KeyframeStyle expected=mode==0 ? imported : follow && time==30 ? original : new KeyframeStyle();
                        check(key.getStyle().equals(expected),"authored key style @ "+time+" follow="+follow+" enabled="+(mode==1));
                    }
                    for(var frame:baked) if(frame.tick()>0 && frame.tick()<60
                        && clip.fullBodyKeyTicks().stream().noneMatch(t->Math.abs(frame.tick()-t)<.0001F)) {
                        var key=channel.getKeyframes().stream().filter(k->Math.abs(k.getTick()-(start+frame.tick()))<.0001F).findFirst().orElseThrow();
                        check(key.getStyle().equals(imported),"generated gap uses configured style");
                    }
                }
            }
            for(String bone:MotionClip.BONES) {
                KeyframeChannel<PoseTransform> off=results[0].get(TrackId.bone("",bone)),on=results[1].get(TrackId.bone("",bone));
                check(off.getKeyframes().size()==on.getKeyframes().size(),"style switch does not change key count");
                for(int n=0;n<on.getKeyframes().size();n++) check(on.get(n).getValue().equals(off.get(n).getValue()),"style switch does not preserve old poses");
            }
        }
        for(String invalid:new String[]{"[-1]","[0,0]","[60,0]","[61]","[0.5]","[true]"}) {
            var data=template.deepCopy();
            var frames=new JsonArray();
            for(var frame:bound.frames()) {
                var sample=template.getAsJsonArray("frames").get(0).getAsJsonObject().deepCopy();
                sample.addProperty("tick",frame.tick());frames.add(sample);
            }
            data.add("frames",frames);data.add("full_body_key_ticks",JsonParser.parseString(invalid));
            try {MotionClip.parse(data.toString());throw new AssertionError("bad authored times accepted");}
            catch(IllegalArgumentException expected) {checks++;}
        }
        System.out.println("BBS_KIMODO_FULL_BODY_STYLE_BAKE_OK "+checks);
    }
}
