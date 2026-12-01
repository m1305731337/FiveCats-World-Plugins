package cn.fivecats.worldstage.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

public final class LevelCapChangeEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final int oldCap;
    private final int newCap;
    public LevelCapChangeEvent(int oldCap, int newCap) {
        this.oldCap = oldCap;
        this.newCap = newCap;
    }
    public int getOldCap(){return oldCap;}
    public int getNewCap(){return newCap;}
    public HandlerList getHandlers(){return HANDLERS;}
    public static HandlerList getHandlerList(){return HANDLERS;}
}
