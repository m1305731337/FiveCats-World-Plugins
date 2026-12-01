package cn.fivecats.worldstage.world;

import org.bukkit.event.*;
public final class OreAwakenEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final org.bukkit.block.Block block;
    public OreAwakenEvent(org.bukkit.block.Block block){this.block=block;}
    public org.bukkit.block.Block block(){return block;}
    public HandlerList getHandlers(){return HANDLERS;}
    public static HandlerList getHandlerList(){return HANDLERS;}
}
