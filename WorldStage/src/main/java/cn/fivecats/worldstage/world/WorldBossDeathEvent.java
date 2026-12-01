package cn.fivecats.worldstage.world;

import org.bukkit.event.*;
public final class WorldBossDeathEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final String id; private final org.bukkit.entity.LivingEntity entity;
    public WorldBossDeathEvent(String id,org.bukkit.entity.LivingEntity entity){this.id=id;this.entity=entity;}
    public String id(){return id;} public org.bukkit.entity.LivingEntity entity(){return entity;}
    public HandlerList getHandlers(){return HANDLERS;}
    public static HandlerList getHandlerList(){return HANDLERS;}
}
