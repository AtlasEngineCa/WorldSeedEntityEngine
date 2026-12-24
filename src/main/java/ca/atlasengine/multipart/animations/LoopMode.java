package ca.atlasengine.multipart.animations;

/**
 * Playback loop behavior for a Blockbench / Bedrock animation clip.
 */
public enum LoopMode {
    /** Play once from start to end and stop. */
    ONCE,
    /** Loop continuously from start to end. */
    LOOP,
    /** Play once and hold on the final frame indefinitely until stopped or replaced ({@code hold_on_last_frame}). */
    HOLD
}
