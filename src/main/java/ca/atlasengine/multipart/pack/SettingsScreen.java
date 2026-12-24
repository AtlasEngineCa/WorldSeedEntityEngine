package ca.atlasengine.multipart.pack;

import net.minestom.server.entity.Player;

import java.util.function.Consumer;

/**
 * The screen on which a player picks their render settings. Give your own to
 * {@link PackChooser.BlackScreenGate#withScreen}: it can be a dialog, an inventory, a world with signs
 * or a web page. WSEE saves the settings it hands back, sends the pack that belongs to them and, for a
 * player who is joining, opens the way into the world.
 *
 * <pre>{@code
 * gate.withScreen((player, current, reason, chosen) -> {
 *     Inventory menu = new Inventory(InventoryType.CHEST_1_ROW, Component.text("Your graphics card"));
 *     menu.setItemStack(3, ItemStack.of(Material.LIME_DYE).withCustomName(Component.text("NVIDIA, AMD or Intel")));
 *     menu.setItemStack(5, ItemStack.of(Material.WHITE_DYE).withCustomName(Component.text("Mac")));
 *     menu.eventNode().addListener(InventoryPreClickEvent.class, click -> {
 *         click.setCancelled(true);
 *         if (click.getSlot() != 3 && click.getSlot() != 5) return;
 *         player.closeInventory();
 *         chosen.accept(current.withGpuEnabled(true)
 *                 .withPackProfile(click.getSlot() == 5 ? ShaderPackProfile.APPLE : ShaderPackProfile.DEFAULT));
 *     });
 *     player.openInventory(menu);
 * });
 * }</pre>
 */
@FunctionalInterface
public interface SettingsScreen {
    /** Why the screen opens. */
    enum Reason {
        /** The player joins and has no settings yet. They wait on a black screen until {@code chosen} is called. */
        JOIN,
        /** The player typed {@code /pack}. They may close the screen without choosing. */
        COMMAND,
        /** The player's game could not load the shader pack. {@code current} holds the settings that failed. */
        LOAD_FAILED
    }

    /**
     * Shows the screen.
     *
     * @param current the player's settings so far, {@link PlayerRenderSettings#unset()} for a new player
     * @param chosen  call this with the new settings, at once or later, from any thread. Settings without a
     *                pack profile count as {@link ShaderPackProfile#DEFAULT}.
     */
    void open(Player player, PlayerRenderSettings current, Reason reason, Consumer<PlayerRenderSettings> chosen);
}
