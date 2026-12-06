package com.waitye.bbskimodo;

import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.data.types.MapType;
import mchorse.bbs_mod.utils.keyframes.KeyframeChannel;
import mchorse.bbs_mod.utils.keyframes.KeyframeSegment;
import mchorse.bbs_mod.utils.keyframes.factories.IKeyframeFactory;
import java.util.Objects;

/** A local splice with its original evaluator retained outside the write interval.
 * Normal BBS keys remain editable. Interior keys do not reshape exterior splines
 * or truncate exterior loops. The original evaluator travels with film/undo data. */
public class RangeChannel<T> extends KeyframeChannel<T> {
    private static final ThreadLocal<Integer> LOAD_DEPTH=ThreadLocal.withInitial(()->0);
    private static final String DATA = "kimodo_range_curve";
    private MapType original;
    private float begin, end;
    private RangeChannel<T> exterior;
    private KeyframeChannel<T> interior;
    private final java.util.List<Local<T>> local = new java.util.ArrayList<>();
    private static final class Local<T> {
        final float begin,end;final RangeChannel<T> source;final BaseType visible;
        long fingerprint;boolean initialized,enabled;
        Local(float begin,float end,RangeChannel<T> source,BaseType visible){this.begin=begin;this.end=end;this.source=source;this.visible=visible;}
    }
    private BaseType visible(float a,float b) {
        var keys=new mchorse.bbs_mod.data.types.ListType();
        for(var key:getKeyframes())if(key.getTick()>=a && key.getTick()<=b)keys.add(key.toData().copy());
        return keys;
    }
    /** Exact closed interval override, independent of editable neighbouring spline keys. */
    public void keep(KeyframeChannel<T> source,float a,float b) {
        if(!Float.isFinite(a)||!Float.isFinite(b)||a>b)throw new IllegalArgumentException("Invalid protected curve range");
        var copy=new RangeChannel<T>(getId(),getFactory());copy.fromData(source.toData().copy());
        local.add(new Local<>(a,b,copy,visible(a,b)));
    }
    private boolean active(Local<T> item) {
        if(!FAST_SIGNATURE)return item.visible.equals(visible(item.begin,item.end));
        long fingerprint=0;
        for(var key:getKeyframes())if(key.getTick()>=item.begin&&key.getTick()<=item.end)
            fingerprint=Long.rotateLeft(fingerprint,13)*0x9e3779b97f4a7c15L+key.contentHash();
        if(!item.initialized||item.fingerprint!=fingerprint) {
            item.enabled=item.visible.equals(visible(item.begin,item.end));item.fingerprint=fingerprint;item.initialized=true;
        }
        return item.enabled;
    }
    /** Canonical evaluator projection used by source guards; excludes unrelated keys. */
    BaseType projected(float a,float b) {
        for(int i=local.size()-1;i>=0;i--) {
            var item=local.get(i);
            if(a>=item.begin && b<=item.end && active(item))return item.source.projected(a,b);
        }
        var data=(MapType)super.toData().copy();
        var keys=new mchorse.bbs_mod.data.types.ListType();var frames=getKeyframes();
        for(int i=0;i<frames.size();i++) {
            var k=frames.get(i);
            if(k.getTick()>=a && k.getTick()<=b || k.getTick()<a && (i+2>=frames.size()||frames.get(i+2).getTick()>=a)
                || k.getTick()>b && (i<2||frames.get(i-2).getTick()<=b))keys.add(k.toData().copy());
        }
        data.put("keyframes",keys);
        if(original!=null) {
            var source=new RangeChannel<T>(getId(),getFactory());source.fromData(original.copy());
            if(b<begin||a>end){rebuild();return exterior.projected(a,b);}
            if(a<begin||b>end) {
                var parts=new mchorse.bbs_mod.data.types.ListType();
                if(a<begin)parts.add(source.projected(a,Math.min(b,begin)));
                parts.add(data);
                if(b>end)parts.add(source.projected(Math.max(a,end),b));
                return parts;
            }
        }
        return data;
    }
    private BaseType cachedKeys, cachedLoops;
    private long cachedFingerprint;
    private static final boolean FAST_SIGNATURE = hasContentHash();

    private static boolean hasContentHash() {
        try {mchorse.bbs_mod.utils.keyframes.Keyframe.class.getMethod("contentHash");return true;}
        catch(NoSuchMethodException absent) {return false;}
    }

    public RangeChannel(String id, IKeyframeFactory<T> factory) { super(id, factory); }

    public void protect(KeyframeChannel<T> source, float begin, float end) {
        this.original = (MapType) source.toData().copy();
        this.begin = begin; this.end = end;
        invalidate();
    }

    private void invalidate() { exterior=null; interior=null; cachedKeys=null; cachedLoops=null; }

    private void rebuild() {
        // Key values and handles can be changed in-place by BBS, without a channel
        // notification. Compare serialized keys as well as loops before reusing.
        long fingerprint=getKeyframes().size();
        if(FAST_SIGNATURE) {
            for(var key:getKeyframes())fingerprint=Long.rotateLeft(fingerprint,13)*0x9e3779b97f4a7c15L+key.contentHash();
            for(var loop:getLoops())fingerprint=Long.rotateLeft(fingerprint,13)*0x9e3779b97f4a7c15L+loop.hashCode();
            if(exterior!=null && fingerprint==cachedFingerprint)return;
        }
        MapType current = FAST_SIGNATURE ? null : (MapType)super.toData();
        BaseType keys=current==null ? null : current.get("keyframes"), loops=current==null ? null : current.get("loops");
        if (!FAST_SIGNATURE && exterior!=null && Objects.equals(keys,cachedKeys) && Objects.equals(loops,cachedLoops)) return;
        exterior=new RangeChannel<>(getId(),getFactory());
        exterior.fromData(original.copy());
        for (int i=exterior.getKeyframes().size()-1;i>=0;i--) {
            float tick=exterior.get(i).getTick();
            if (tick<begin || tick>end) exterior.remove(i);
        }
        interior=new KeyframeChannel<>(getId(),getFactory());
        for (var key:getKeyframes()) {
            var target=key.getTick()<begin || key.getTick()>end ? exterior : interior;
            var copy=new mchorse.bbs_mod.utils.keyframes.Keyframe<T>("",getFactory());
            copy.fromData(key.toData().copy()); target.add(copy);
        }
        // Evaluate loops against the restored original interior keys; generated
        // keys must not shorten the loop's original effective playback interval.
        for (var loop:new java.util.ArrayList<>(exterior.getLoops())) exterior.removeLoop(loop.id());
        for (var loop:getLoops()) exterior.putLoop(loop);
        exterior.sort(); interior.sort();
        cachedFingerprint=fingerprint;
        cachedKeys=keys==null ? null : keys.copy(); cachedLoops=loops==null ? null : loops.copy();
    }

    @Override public KeyframeSegment<T> findSegment(float ticks) {
        for(int i=local.size()-1;i>=0;i--) {var item=local.get(i);if(ticks>=item.begin && ticks<=item.end && active(item))return item.source.findSegment(ticks);}
        if (original==null || isEmpty()) return super.findSegment(ticks);
        rebuild();
        return ticks>=begin && ticks<=end ? interior.findSegment(ticks) : exterior.findSegment(ticks);
    }

    @Override public float getSourceTick(float ticks) {
        for(int i=local.size()-1;i>=0;i--){var item=local.get(i);if(ticks>=item.begin&&ticks<=item.end&&active(item))return ticks;}
        return original!=null && ticks>=begin && ticks<=end ? ticks : super.getSourceTick(ticks);
    }

    @Override public BaseType toData() {
        MapType data=(MapType)super.toData();
        if (original!=null) {
            MapType range=new MapType(); range.putFloat("begin",begin); range.putFloat("end",end);
            range.put("original",original.copy()); data.put(DATA,range);
        }
        if(!local.isEmpty()) {
            var list=new mchorse.bbs_mod.data.types.ListType();
            for(var item:local) {var entry=new MapType();entry.putFloat("begin",item.begin);entry.putFloat("end",item.end);
                entry.put("source",item.source.toData());entry.put("visible",item.visible.copy());list.add(entry);}
            data.put("kimodo_local_curves",list);
        }
        return data;
    }

    @Override public void fromData(BaseType data) {
        int depth=LOAD_DEPTH.get();if(depth>=64)throw new IllegalArgumentException("Protected curve nesting exceeds 64; flatten or recapture the source");
        LOAD_DEPTH.set(depth+1);
        try {loadData(data);} finally {if(depth==0)LOAD_DEPTH.remove();else LOAD_DEPTH.set(depth);}
    }
    private void loadData(BaseType data) {
        original=null; local.clear(); invalidate(); super.fromData(data);
        if (data.isMap() && data.asMap().has(DATA)) {
            MapType range=data.asMap().getMap(DATA);
            begin=range.getFloat("begin"); end=range.getFloat("end");
            if (!Float.isFinite(begin) || !Float.isFinite(end) || begin>=end || !range.has("original"))
                throw new IllegalArgumentException("Invalid saved Kimodo range curve");
            original=(MapType)range.getMap("original").copy();
        }
        if(data.isMap() && data.asMap().has("kimodo_local_curves")) {
            var entries=data.asMap().getList("kimodo_local_curves");
            if(entries.size()>1024)throw new IllegalArgumentException("Too many protected curve intervals");
            for(var raw:entries) {var entry=raw.asMap();float a=entry.getFloat("begin"),b=entry.getFloat("end");
                if(!Float.isFinite(a)||!Float.isFinite(b)||a>b)throw new IllegalArgumentException("Invalid protected curve range");
                var source=new RangeChannel<T>(getId(),getFactory());source.fromData(entry.get("source"));
                local.add(new Local<>(a,b,source,entry.get("visible").copy()));}
        }
    }

    @Override public void moveX(float offset) {
        // Discard superseded evaluators before shifting, so a manual edit cannot revive one.
        local.removeIf(item -> !active(item));
        if (original!=null) {
            var source=new RangeChannel<T>(getId(),getFactory()); source.fromData(original.copy());
            source.moveX(offset); original=(MapType)source.toData(); begin+=offset;end+=offset;invalidate();
        }
        super.moveX(offset);
        for(int i=0;i<local.size();i++) {var item=local.get(i);item.source.moveX(offset);
            local.set(i,new Local<>(item.begin+offset,item.end+offset,item.source,visible(item.begin+offset,item.end+offset)));}
    }

    @Override public void removeAll() {
        original=null; local.clear(); invalidate(); super.removeAll();
    }

    @Override public void remove(int index) {
        super.remove(index);
        if(isEmpty()) {original=null;local.clear();invalidate();}
    }

    @Override public void copyKeyframes(KeyframeChannel<T> source) {
        super.copyKeyframes(source);
        original=null; local.clear(); invalidate();
        if (source instanceof RangeChannel<?> range && range.original!=null) {
            original=(MapType)range.original.copy(); begin=range.begin; end=range.end;
        }
        if(source instanceof RangeChannel<?> range && !range.local.isEmpty()) {
            var saved=source.toData();fromData(saved);
        }
    }
}
