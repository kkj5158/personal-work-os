package com.kafka.backend.diet;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.Supplier;

/** Only immutable JPEG previews. The caller rechecks visibility on every request. */
final class CameraPreviewCache {
    private record Key(UUID owner, UUID image) {}
    private static final int LIMIT = 12 * 1024 * 1024;
    private final LinkedHashMap<Key,byte[]> entries = new LinkedHashMap<>(64, .75f, true);
    private int bytes;

    byte[] read(UUID owner, UUID image, int edge, Supplier<byte[]> load) throws IOException {
        if (edge != 400) return DietCameraThumbnail.resize(load.get(), edge);
        Key key = new Key(owner, image);
        synchronized (entries) {
            byte[] hit = entries.get(key);
            if (hit != null) return hit;
        }
        byte[] preview = DietCameraThumbnail.resize(load.get(), edge);
        synchronized (entries) {
            if (entries.putIfAbsent(key, preview) == null) bytes += preview.length;
            while (entries.size() > 160 || bytes > LIMIT)
                bytes -= entries.pollFirstEntry().getValue().length;
        }
        return preview;
    }
}
