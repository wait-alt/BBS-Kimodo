package com.waitye.bbskimodo;

import com.google.gson.*;
import java.util.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Self contained motion payloads travel with the film, including after the bridge job is deleted. */
final class KimodoStoredMotion {
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();
    private static final String PACKED_PREFIX = "bbs-kimodo-motion/gzip1:";
    static String encode(MotionClip clip) {
        JsonObject json = new JsonObject();
        json.addProperty("schema", clip.profile()==null?"bbs-kimodo-motion/1":"bbs-kimodo-motion/2");
        if(clip.profile()!=null)json.add("profile",clip.profile().toJson());
        json.addProperty("rig", clip.profile()==null?"star-3.6-welded-thick":clip.profile().hash());
        json.addProperty("source", clip.source());
        json.add("bind", GSON.toJsonTree(clip.bind()));
        json.add("frames", GSON.toJsonTree(clip.frames()));
        json.add("full_body_key_ticks", GSON.toJsonTree(clip.fullBodyKeyTicks()));
        String raw = json.toString();
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
                gzip.write(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            String packed = PACKED_PREFIX + Base64.getEncoder().encodeToString(bytes.toByteArray());
            return packed;
        } catch (IOException error) {
            throw new IllegalArgumentException("Cannot compress stored motion", error);
        }
    }
    static String unpack(String value) {
        if (value == null || !value.startsWith(PACKED_PREFIX)) return value;
        try {
            byte[] compressed = Base64.getDecoder().decode(value.substring(PACKED_PREFIX.length()));
            try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed));
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = gzip.read(buffer)) != -1) {
                    if (out.size() + count > 256 * 1024 * 1024)
                        throw new IllegalArgumentException("Stored motion decompressed payload is too large");
                    out.write(buffer, 0, count);
                }
                String raw = out.toString(java.nio.charset.StandardCharsets.UTF_8);
                return raw;
            }
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid compressed stored motion", error);
        }
    }
    static MotionClip slice(MotionClip clip, double from, double to) {
        if (!(from >= 0 && to > from && to <= clip.frames().get(clip.frames().size()-1).tick()+.001))
            throw new IllegalArgumentException("Motion slice outside result");
        var ticks = new TreeSet<Float>(); ticks.add((float)from); ticks.add((float)to);
        for (var frame : clip.frames()) if (frame.tick() > from && frame.tick() < to) ticks.add(frame.tick());
        var frames = ticks.stream().map(t -> new MotionClip.Frame((float)(t-from),MotionClipSampler.sample(clip,t).bones(),MotionClipSampler.sample(clip,t).soma())).toList();
        return new MotionClip(clip.bind(),frames,clip.source(),"",null,null,
            clip.fullBodyKeyTicks().stream().filter(t -> t>=from && t<=to).map(t -> (float)(t-from)).toList(),clip.profile());
    }
    static MotionClip fit(MotionClip clip, double length) {
        double scale = length / clip.frames().get(clip.frames().size()-1).tick();
        if (!Double.isFinite(scale) || scale <= 0) throw new IllegalArgumentException("Invalid motion duration");
        return new MotionClip(clip.bind(),clip.frames().stream().map(f -> new MotionClip.Frame((float)(f.tick()*scale),f.bones(),f.soma())).toList(),
            clip.source(),"",null,null,clip.fullBodyKeyTicks().stream().map(t -> (float)(t*scale)).toList(),clip.profile());
    }
    static MotionClip bind(KimodoTimelineModel.PromptStrip strip, String film, String actor, String hash) {
        if (strip.startTick()!=Math.rint(strip.startTick()) || strip.endTick()!=Math.rint(strip.endTick()))
            throw new IllegalArgumentException("Apply requires integer strip bounds");
        MotionClip clip = fit(MotionClip.parse(strip.motionJson()),strip.endTick()-strip.startTick());
        return new MotionClip(clip.bind(),clip.frames(),clip.source(),"",null,
            new MotionClip.EditRange(strip.id(),film,actor,(int)strip.startTick(),(int)strip.endTick(),hash,"stored-bbs",1),clip.fullBodyKeyTicks(),clip.profile());
    }
}
