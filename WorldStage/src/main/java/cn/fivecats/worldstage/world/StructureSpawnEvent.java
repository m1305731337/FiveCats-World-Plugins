package cn.fivecats.worldstage.world;

import org.bukkit.event.*;
public final class StructureSpawnEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final String id; private final org.bukkit.Location location;
    public StructureSpawnEvent(String id,org.bukkit.Location location){this.id=id;this.location=location.clone();}
    public String id(){return id;} public org.bukkit.Location location(){return location.clone();}
    public HandlerList getHandlers(){return HANDLERS;}
    public static HandlerList getHandlerList(){return HANDLERS;}
}
