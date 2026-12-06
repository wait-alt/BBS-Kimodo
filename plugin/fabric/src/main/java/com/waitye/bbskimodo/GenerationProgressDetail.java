package com.waitye.bbskimodo;

import com.google.gson.JsonObject;

/** Measured units within the current phase; there is no estimated whole-job percentage. */
public record GenerationProgressDetail(int candidate,int candidates,int segment,int segments,int completed,int total) {
    public static GenerationProgressDetail parse(JsonObject job) {
        try {
            var detail=job.getAsJsonObject("progress_detail");
            if(detail==null || !"bbs-kimodo-progress/1".equals(MotionServiceClient.string(detail,"schema")))return null;
            for(String key:java.util.List.of("candidate","candidates","segment","segments","completed","total")) {
                var value=detail.getAsJsonPrimitive(key);
                if(!value.isNumber() || !Double.isFinite(value.getAsDouble()) || value.getAsDouble()<0
                    || value.getAsDouble()>Integer.MAX_VALUE || value.getAsDouble()!=Math.rint(value.getAsDouble()))return null;
            }
            var result=new GenerationProgressDetail(detail.get("candidate").getAsInt(),detail.get("candidates").getAsInt(),
                detail.get("segment").getAsInt(),detail.get("segments").getAsInt(),detail.get("completed").getAsInt(),detail.get("total").getAsInt());
            if(result.candidate<1 || result.candidate>result.candidates || result.candidates>10 || result.segment>result.segments
                || result.total>0 && result.completed>result.total)return null;
            return result;
        } catch(RuntimeException malformed) {return null;}
    }
    public double fraction(String phase) {return phase.equals("sampling") && total>0 ? (double)completed/total : -1;}
}
