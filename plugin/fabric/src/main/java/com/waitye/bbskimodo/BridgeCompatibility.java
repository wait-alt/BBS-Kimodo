package com.waitye.bbskimodo;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.List;

/** One contract for connection checks, direct launch and native generation. */
final class BridgeCompatibility {
    static final List<String> REQUIRED = List.of("native_conditions", "generation_options_v1",
        "multi_candidates_v1", "whole_sequence_postprocess", "local_channel_protection", "target_profile_contract_v1", "soma77_joint_tracks_v1", "local_freeze_merge_v2", "native_full_body_rotations_v1");
    static String describe(JsonObject data) {
        String version=MotionServiceClient.string(data,"bridge_version");
        String source=MotionServiceClient.string(data,"bridge_path");
        return "版本 "+(version.isBlank()?"未知（旧 Bridge）":version)+"；来源 "+(source.isBlank()?"未知":source);
    }
    static void requireNative(JsonObject data, String endpoint) {
        var missing=REQUIRED.stream().filter(key -> !data.has("capabilities")
            || !data.get("capabilities").isJsonArray() || !data.getAsJsonArray("capabilities").contains(new JsonPrimitive(key))).toList();
        if(!"bbs-kimodo".equals(MotionServiceClient.string(data,"service"))
            || !data.has("protocol") || data.get("protocol").getAsInt()!=1
            || !data.has("protocol_revision") || data.get("protocol_revision").getAsInt()<4 || !missing.isEmpty())
            throw new IllegalArgumentException("Bridge 不兼容："+endpoint+"；"+describe(data)
                +"；缺少 "+(missing.isEmpty()?"协议修订 4":String.join("、",missing))
                +"。请使用与当前插件配套的 Bridge；旧端口被占用时，在启动设置和连接地址中改用同一个新端口。");
    }
    static void requireReady(JsonObject data) {
        for(String field:List.of("torch_installed","dependencies_ready","weights_ready"))
            if(!data.has(field) || !data.get(field).getAsBoolean())
                throw new IllegalArgumentException("Bridge 尚未就绪："+field+"；"
                    +MotionServiceClient.string(data,"environment_error")+"；"+MotionServiceClient.string(data,"weights_error"));
    }
}
