package ca.atlasengine.multipart.animations;

import java.io.DataOutput;
import java.io.IOException;

/** A cache key that also means something in another run of the server. */
@org.jetbrains.annotations.ApiStatus.Internal
public interface ContentKey {
    /** Writes everything two equal keys have in common; false when that has no lasting form. */
    boolean writeContent(DataOutput out) throws IOException;
}
