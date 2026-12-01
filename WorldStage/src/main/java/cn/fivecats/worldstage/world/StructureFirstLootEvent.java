package cn.fivecats.worldstage.world;

import org.bukkit.event.*;
public final class StructureFirstLootEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final String id; private final org.bukkit.Location location; private final java.util.UUID player;
    public StructureFirstLootEvent(String id,org.bukkit.Location location,java.util.UUID player){this.id=id;this.location=location.clone();this.player=player;}
    public String id(){return id;} public org.bukkit.Location location(){return location.clone();} public java.util.UUID player(){return player;}
    public HandlerList getHandlers(){return HANDLERS;}
    public static HandlerList getHandlerList(){return HANDLERS;}
}
