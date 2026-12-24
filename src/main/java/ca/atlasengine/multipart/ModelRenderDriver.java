package ca.atlasengine.multipart;

import net.minestom.server.entity.Player;

/** Optional visual driver. Gameplay bones and the model's viewer set remain owned by the model. */
public interface ModelRenderDriver extends AutoCloseable {
    void beforeDraw();
    /**
     * Called before the first model of a tick is drawn, on any thread, at the same time as other models: may work out what
     * {@link #beforeDraw} needs, but changes nothing that anybody else can see.
     */
    default void prepareTick() {}
    default boolean defersHitboxDrawUntilFrame() { return false; }
    /** Opt in to one complete animation update at tick end, after gameplay API mutations.
     * Includes drawing, channel advancement, callbacks and effects; never an extra update. */
    default boolean animationTickAtEnd() { return false; }
    /** True while every visual display bone is suppressed (rendered on the GPU), so draw() can skip them. */
    default boolean suppressesVisualBones() { return false; }
    /**
     * Number of server ticks by which the rendered client visual lags behind the server's live
     * animation tick (for example {@code 3} ticks in lookahead GPU playback, {@code 0} on CPU).
     * Used to phase-align locators, particle emitters, and animation effects with the visible mesh.
     */
    default int playbackLagTicks() { return 0; }
    /**
     * The animation handler that installed this driver was destroyed.
     * @return whether the driver stays and keeps drawing the model; otherwise it is removed
     */
    default boolean animationHandlerDestroyed() { return false; }
    /** Whether a new animation handler may put its own driver in this one's place. */
    default boolean replaceable() { return false; }
    void viewerAdded(Player player);
    void viewerRemoved(Player player);
    default void modelDestroyed() { close(); }
    @Override void close();
}
