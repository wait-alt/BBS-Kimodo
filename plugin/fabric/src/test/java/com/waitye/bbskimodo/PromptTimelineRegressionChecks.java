package com.waitye.bbskimodo;

import java.util.List;

public final class PromptTimelineRegressionChecks {
    private static int checks;
    private static void check(boolean pass) { checks++; if (!pass) throw new AssertionError("Prompt timeline " + checks); }
    private static void rejects(Runnable action) {
        try { action.run(); throw new AssertionError("Invalid timeline accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    public static void run() {
        var timeline = new PromptTimeline(); timeline.initialize("Walk.", 4);
        timeline.split(); check(timeline.selected == 1 && timeline.segments.size() == 2);
        timeline.prompt("Stand."); check(timeline.segments.get(0).end() == 2);
        var frozen = timeline.request(4);
        timeline.selected = 0; timeline.end(1.51, 4);
        check(timeline.segments.get(0).end() == 1.51 && frozen.segments().get(0).end() == 2);
        timeline.end(.1, 4); check(timeline.segments.get(0).end() == 1.51);
        timeline.end(3.9, 4); check(timeline.segments.get(0).end() == 1.51);
        timeline.selected = 1; timeline.end(3, 4); check(timeline.segments.get(1).end() == 4);
        timeline.rescale(4, 8); check(timeline.segments.get(0).end() == 3.02 && timeline.segments.get(1).end() == 8);
        timeline.delete(); check(timeline.segments.size() == 1 && timeline.segments.get(0).end() == 8);
        timeline.delete(); check(timeline.segments.size() == 1);
        timeline.split(); timeline.selected = 0; timeline.delete();
        check(timeline.selected == 0 && timeline.segments.get(0).end() == 8);
        timeline.prompt(""); rejects(() -> timeline.request(8));
        timeline.prompt("Walk."); timeline.split(); timeline.split(); timeline.split(); timeline.split();
        int count = timeline.segments.size(); timeline.split(); check(timeline.segments.size() == count);
        rejects(() -> new PromptTimeline.Request(List.of()).json(4));
        rejects(() -> new PromptTimeline.Request(List.of(new PromptTimeline.Segment(Double.NaN, "walk"))).json(4));
        rejects(() -> new PromptTimeline.Request(List.of(new PromptTimeline.Segment(3, "walk"))).json(4));
        rejects(() -> new PromptTimeline.Request(List.of(new PromptTimeline.Segment(.1, "walk"), new PromptTimeline.Segment(4, "stand"))).json(4));
        rejects(() -> new PromptTimeline.Request(List.of(new PromptTimeline.Segment(4, "x".repeat(2001)))).json(4));
        var request = new PromptTimeline.Request(List.of(new PromptTimeline.Segment(.5, " walk "), new PromptTimeline.Segment(4, "stand")));
        check(request.json(4).get(0).getAsJsonObject().get("prompt").getAsString().equals("walk"));
        System.out.println("BBS_KIMODO_PROMPT_TIMELINE_OK " + checks);
    }
}
