package com.waitye.bbskimodo;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;

/** Cumulative segment ends in seconds; frozen requests survive editor changes. */
public final class PromptTimeline {
    public record Segment(double end, String prompt) {}
    public record Request(List<Segment> segments) {
        public Request { segments = List.copyOf(segments); }
        public JsonArray json(double duration) {
            if (segments.isEmpty() || segments.size() > 8) throw new IllegalArgumentException("Segments require 1..8 timed prompts");
            double previous = 0;
            int previousFrame = 0, chars = 0;
            JsonArray result = new JsonArray();
            for (Segment segment : segments) {
                if (!Double.isFinite(segment.end) || segment.end <= previous || segment.end > duration)
                    throw new IllegalArgumentException("Segment end times must increase within duration");
                if (segment.prompt == null || segment.prompt.isBlank()) throw new IllegalArgumentException("Every segment requires a prompt");
                String prompt = segment.prompt.strip(); chars += prompt.codePointCount(0, prompt.length());
                if (chars > 2000) throw new IllegalArgumentException("Segment prompts must total at most 2000 characters");
                int frame = Math.abs(segment.end - duration) < 1e-8 ? EditorRangeTiming.modelFrames(duration) : frame(segment.end, duration);
                if (frame - previousFrame < 15) throw new IllegalArgumentException("Each segment requires at least 15 generated frames");
                JsonObject item = new JsonObject(); item.addProperty("end", segment.end); item.addProperty("prompt", prompt); result.add(item);
                previous = segment.end; previousFrame = frame;
            }
            if (Math.abs(previous - duration) > 1e-8) throw new IllegalArgumentException("Final segment must end at total duration");
            result.get(result.size() - 1).getAsJsonObject().addProperty("end", duration);
            return result;
        }
        public String summary() { return String.join(" ", segments.stream().map(s -> s.prompt.strip()).toList()); }
    }
    private static int frame(double seconds, double duration) {
        return Math.min(EditorRangeTiming.modelFrames(duration) - 1, (int)Math.floor(seconds * 30 + .5)) + 1;
    }
    public final List<Segment> segments = new ArrayList<>();
    public boolean enabled;
    public int selected;
    public void initialize(String prompt, double duration) {
        if (segments.isEmpty()) segments.add(new Segment(duration, prompt));
    }
    public void prompt(String text) {
        if (!segments.isEmpty()) segments.set(selected, new Segment(segments.get(selected).end, text));
    }
    public void split() {
        if (segments.isEmpty() || segments.size() >= 8) return;
        Segment current = segments.get(selected);
        double start = selected == 0 ? 0 : segments.get(selected - 1).end;
        double middle = (start + current.end) / 2;
        if (frame(middle, current.end) - frame(start, current.end) < 15 || frame(current.end, current.end) - frame(middle, current.end) < 15) return;
        segments.set(selected, new Segment(middle, current.prompt));
        segments.add(selected + 1, current); selected++;
    }
    public void delete() {
        if (segments.size() <= 1) return;
        Segment removed = segments.remove(selected);
        if (selected == segments.size()) {
            selected--; Segment prior = segments.get(selected);
            segments.set(selected, new Segment(removed.end, prior.prompt));
        }
    }
    public void end(double value, double duration) {
        if (selected >= segments.size() - 1 || !Double.isFinite(value)) return;
        double start = selected == 0 ? 0 : segments.get(selected - 1).end;
        double next = segments.get(selected + 1).end;
        int nextFrame = Math.abs(next - duration) < 1e-8 ? EditorRangeTiming.modelFrames(duration) : frame(next, duration);
        if (value <= start || value >= next || frame(value, duration) - frame(start, duration) < 15 || nextFrame - frame(value, duration) < 15) return;
        Segment s = segments.get(selected); segments.set(selected, new Segment(value, s.prompt));
    }
    public void rescale(double oldDuration, double newDuration) {
        for (int i = 0; i < segments.size(); i++) {
            Segment s = segments.get(i); segments.set(i, new Segment(i == segments.size() - 1 ? newDuration : s.end * newDuration / oldDuration, s.prompt));
        }
    }
    public Request request(double duration) { Request r = new Request(segments); r.json(duration); return r; }
}
