package ca.atlasengine.multipart.events;

import ca.atlasengine.multipart.GenericModel;
import ca.atlasengine.multipart.animations.AnimationHandler;
import org.jetbrains.annotations.NotNull;

public record AnimationCompleteEvent(@NotNull GenericModel model, String animation,
                                     AnimationHandler.AnimationDirection direction) implements ModelEvent {
}
