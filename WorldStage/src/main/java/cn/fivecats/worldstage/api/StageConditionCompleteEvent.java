package cn.fivecats.worldstage.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

public final class StageConditionCompleteEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final String conditionId;
    private final int stage;
    public StageConditionCompleteEvent(String conditionId, int stage) {
        this.conditionId = conditionId;
        this.stage = stage;
    }
    public String getConditionId(){return conditionId;}
    public int getStage(){return stage;}
    public HandlerList getHandlers(){return HANDLERS;}
    public static HandlerList getHandlerList(){return HANDLERS;}
}
