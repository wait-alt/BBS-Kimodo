package com.waitye.bbskimodo;

import mchorse.bbs_mod.data.types.BaseType;
import mchorse.bbs_mod.data.types.ListType;
import mchorse.bbs_mod.data.types.StringType;
import mchorse.bbs_mod.settings.values.core.ValueString;

/** BBS strings use writeUTF (65535 bytes). Chunk the entire timeline, including bake metadata. */
public final class KimodoTimelineValue extends ValueString {
    public KimodoTimelineValue(String id) { super(id, ""); }

    @Override public BaseType toData() {
        ListType chunks = new ListType();
        String text = get();
        // At most three modified-UTF bytes per Java char, including surrogate halves.
        for (int i = 0; i < text.length(); i += 16000)
            chunks.add(new StringType(text.substring(i, Math.min(text.length(), i + 16000))));
        return chunks;
    }

    @Override public void fromData(BaseType data) {
        if (data instanceof ListType chunks) {
            StringBuilder text = new StringBuilder();
            for (BaseType chunk : chunks) {
                if (!(chunk instanceof StringType string))
                    throw new IllegalArgumentException("Invalid Kimodo timeline chunk");
                text.append(string.value);
            }
            this.value = text.toString();
        } else {
            // Existing films and internal atomic edits still use the original string representation.
            super.fromData(data);
        }
    }
}
