package cn.fivecats.worldstage.play;

import org.bukkit.inventory.ItemStack;

/**
 * Register with Bukkit ServicesManager to identify CloudForge/custom items. Return null for vanilla
 * items.
 */
@FunctionalInterface
public interface CustomItemResolver {
  String id(ItemStack stack);
}
