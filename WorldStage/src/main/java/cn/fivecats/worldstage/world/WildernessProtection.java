package cn.fivecats.worldstage.world;

import org.bukkit.Location;

/** Register a Bukkit service to protect claims of CloudWorlds or a custom claim provider.
 * Called on the primary server thread before WorldStage modifies terrain. */
public interface WildernessProtection {
    boolean isClaimed(Location location);
    /** Return IDs of claims intersecting the exterior of a square before a season boundary contracts. */
    default java.util.Collection<String> outside(org.bukkit.World world,double centerX,double centerZ,double radius){return java.util.List.of();}
}
