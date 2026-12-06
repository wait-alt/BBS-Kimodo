package com.waitye.bbskimodo;

import java.util.List;
import java.util.Set;

/** Regression checks for the 0.5 native BBS timeline metadata model. */
public final class KimodoTimelineRegressionChecks {
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError("Kimodo timeline check failed: " + message);
    }

    private static void rejects(Runnable action, String message) {
        try {
            action.run();
            throw new AssertionError("Accepted invalid timeline: " + message);
        } catch (IllegalArgumentException expected) {
            checks++;
        }
    }

    public static void run() {
        var timeline = new KimodoTimelineModel();
        timeline.add(new KimodoTimelineModel.PromptStrip(100, 160, " walk "));
        timeline.add(new KimodoTimelineModel.PromptStrip(200, 240, "turn"));
        timeline.add(new KimodoTimelineModel.PromptStrip(300, 340, "stop"));
        check(timeline.selectAdjacent(0, false), "single selection");
        check(timeline.selectAdjacent(1, true), "adjacent selection");
        check(timeline.selectedContiguous().size() == 2, "contiguous selection size");
        check(!timeline.selectAdjacent(2, true) || timeline.selectedContiguous().size() == 3, "selection can extend only to neighbour");
        timeline.selectAdjacent(0, false);
        check(timeline.selectAdjacent(2, true) && timeline.selected().equals(Set.of(0,1,2)), "Shift fills range from anchor");
        check(timeline.strips().size() == 3, "blank space between strips is allowed");
        check(timeline.strips().get(0).prompt().equals("walk"), "prompt is trimmed");

        var placement = new KimodoTimelineModel();
        placement.add(new KimodoTimelineModel.PromptStrip(100, 120, "left"));
        placement.add(new KimodoTimelineModel.PromptStrip(130, 160, "right"));
        int added = placement.addAt(125, 40, "middle");
        check(added == 1, "empty gap insertion index");
        check(placement.strips().get(added).startTick() == 120 && placement.strips().get(added).endTick() == 130,
            "new strip uses the complete limited gap");
        check(placement.selected().equals(Set.of(added)), "new strip becomes the only selected strip");
        int tail = placement.addAt(200, 40, "tail");
        check(placement.strips().get(tail).startTick() == 200 && placement.strips().get(tail).endTick() == 240,
            "new strip retains preferred length in unbounded space");

        rejects(() -> timeline.add(new KimodoTimelineModel.PromptStrip(150, 180, "overlap")), "overlap");
        timeline.select(1, false);
        timeline.select(0, true);
        check(timeline.selectedContiguous().size() == 2, "adjacent strips can be selected together");
        timeline.select(0, false);
        timeline.select(1, true);
        timeline.select(0, true);
        check(timeline.selectedContiguous().size() == 2, "selection order does not matter");
        timeline.select(0, false);
        timeline.select(2, true);
        rejects(timeline::selectedContiguous, "non-contiguous selection");

        timeline.displayUnit(KimodoTimeUnit.SECOND);
        timeline.trackView(KimodoTimelineModel.TrackView.FOUR_LIMBS);
        check(timeline.displayUnit() == KimodoTimeUnit.SECOND, "display unit persists in memory");
        var json = timeline.toJson().toString();
        var restored = KimodoTimelineModel.fromJson(json);
        check(restored.strips().equals(timeline.strips()), "JSON round trip strips");
        check(restored.displayUnit() == KimodoTimeUnit.SECOND, "JSON round trip display unit");
        check(restored.trackView() == KimodoTimelineModel.TrackView.FOUR_LIMBS, "JSON round trip track view");
        restored.selectAdjacent(0, false); restored.selectAdjacent(1, true); restored.selectAdjacent(2, true);
        check(restored.selectFromCanvas(1,true,false,false) && restored.selected().equals(Set.of(0,2)), "Ctrl deselects middle");
        restored.selectFromCanvas(1,true,false,false);
        check(restored.move(0, 1) && restored.selected().size() == 3, "drag preserves selection");
        var ready = new KimodoTimelineModel.PromptStrip(0, 20, "walk").withResult(KimodoTimelineModel.GenerationState.READY, "old");
        check(ready.withBounds(0, 25).state() == KimodoTimelineModel.GenerationState.READY, "resize retains result");
        check(ready.withPrompt("jump").resultVersion().equals("old"), "prompt edit retains result");

        var markers = restored.deriveFullBodyMarkers(List.of(List.of(100, 120, 160), List.of(110, 160, 200), List.of(-1, Double.NaN)));
        check(markers.equals(List.of(100D, 110D, 120D, 160D, 200D)), "full-body marker union");
        rejects(() -> KimodoTimelineModel.fromJson("{\"strips\":[{\"start_tick\":10,\"end_tick\":5,\"prompt\":\"bad\"}]}"), "invalid JSON bounds");
        var blank = new KimodoTimelineModel.PromptStrip(0, 1, "");
        check(blank.prompt().isEmpty() && blank.state() == KimodoTimelineModel.GenerationState.NONE,
            "new strip may start with an empty prompt");
        var geometry = new KimodoTimelineModel();
        geometry.add(new KimodoTimelineModel.PromptStrip(10, 30, "a"));
        geometry.add(new KimodoTimelineModel.PromptStrip(40, 60, "b"));
        check(geometry.move(0, 20), "move strip into available gap");
        check(geometry.strips().get(0).startTick() == 20 && geometry.strips().get(0).endTick() == 40, "move bounds");
        check(!geometry.move(0, 20), "move is clamped by neighbour");
        check(geometry.resize(1, true, 51), "resize left edge");
        check(geometry.strips().get(1).startTick() == 51, "resize start");
        check(geometry.resize(0, false, 35), "resize right edge");
        check(geometry.strips().get(0).endTick() == 35, "resize end");
        check(Math.abs(KimodoTimeUnit.FRAME_30.toTicks(30) - 20) < 0.0001, "30 FPS conversion");
        var batch=new KimodoTimelineModel();
        var a=new KimodoTimelineModel.PromptStrip(10,20,"a");
        var b=new KimodoTimelineModel.PromptStrip(30,40,"b");
        var c=new KimodoTimelineModel.PromptStrip(50,60,"c");
        batch.replaceStrips(List.of(a,b,c));
        batch.selectFromCanvas(0,false,false,false);batch.selectFromCanvas(2,true,false,false);
        check(batch.selected().equals(Set.of(0,2)),"Ctrl permits disjoint edit selection");
        batch.selectFromCanvas(0,false,false,true);
        check(batch.selected().equals(Set.of(0,2)),"grabbing selected body preserves group");
        rejects(batch::selectedContiguous,"disjoint generation remains explicit error");
        check(batch.transformSelected(2,0,100)==10,"group clamps against unselected middle strip");
        check(batch.strips().get(0).startTick()==20 && batch.strips().get(1).startTick()==30 && batch.strips().get(2).startTick()==60,
            "group moves by one shared delta without moving unselected strip");
        check(batch.transformSelected(2,0,-100)==-20,"group clamps at zero");
        batch.replaceStripsPreservingSelection(List.of(b,c,a));
        batch.replaceStripsPreservingSelection(List.of(b,c));
        check(batch.selectedIds().equals(Set.of(c.id())) && batch.selected().equals(Set.of(1)),"deleted ID never selects its old neighbour");
        batch.replaceStrips(List.of(a,b,c));batch.selectAdjacent(0,false);batch.selectAdjacent(2,true);
        check(batch.transformSelected(1,0,5)==5,"adjacent strips move together");
        check(batch.transformSelected(1,1,20)==10,"batch edge resize clamps against neighbours");
        check(batch.strips().stream().allMatch(s->s.endTick()-s.startTick()==20),"all selected right edges resize equally");
        String before=batch.toJson().toString();
        rejects(()->batch.replaceStripsPreservingSelection(List.of(a,b.withBounds(15,40))),"invalid replacement is atomic");
        check(batch.toJson().toString().equals(before) && batch.selected().size()==3,"failed change retains data and selection");
        var custom=new GenerationOptions(3,false,1,4,7,false,.12,987,100);
        var changed=custom.withField(GenerationOptions.defaults(),"numSamples");
        check(changed.numSamples()==1 && changed.seed()==987 && changed.steps()==100 && changed.constraintWeight()==4,
            "batch option edit preserves other strip settings");
        System.out.println("BBS_KIMODO_TIMELINE_MODEL_OK " + checks);
    }
}
