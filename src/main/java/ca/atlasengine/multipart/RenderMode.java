package ca.atlasengine.multipart;

/**
 * Controls how a {@link GenericModel} selects between GPU resource-pack rendering and standard
 * CPU display entities.
 */
public enum RenderMode {
    /**
     * Default mode when a GPU render pack is loaded via {@link ModelEngine#loadRenderPack}:
     * requires GPU rendering. Creating the animation handler logs and throws an
     * {@link IllegalStateException} when the model cannot be set up on the GPU: it is not in the
     * pack, or more instances are alive in this world than the model's {@code maxInstances}.
     *
     * <p>When no render pack has been loaded, models inheriting this default render with standard
     * CPU display entities; explicitly setting {@code GPU_ONLY} without a loaded render pack fails fast.</p>
     */
    GPU_ONLY,

    /**
     * Like {@link #GPU_ONLY}, but a model that cannot be set up on the GPU is drawn with CPU display
     * entities for its whole life. A model that starts on the GPU stays there in either mode.
     */
    AUTO,

    /**
     * Always renders using standard CPU display entities and never leases a GPU map channel.
     * Ideal for static or simple scenery assets (such as props or windmills) that do not need
     * GPU shader compilation or map channels.
     */
    CPU
}
