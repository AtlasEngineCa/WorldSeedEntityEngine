package ca.atlasengine.multipart.events;

import net.minestom.server.event.Event;
import ca.atlasengine.multipart.GenericModel;

public interface ModelEvent extends Event {
    GenericModel model();
}
