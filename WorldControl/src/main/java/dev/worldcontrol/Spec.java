package dev.worldcontrol;

import org.bukkit.configuration.ConfigurationSection;

/** A named rule after global/world inheritance has been resolved. */
public record Spec(String id, ConfigurationSection data, boolean global) { }
