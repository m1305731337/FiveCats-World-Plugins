package cn.fivecats.worldstage.play;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

public final class MilestoneEvent extends PlayerEvent {
  private static final HandlerList HANDLERS = new HandlerList();
  private final String id;

  public MilestoneEvent(Player who, String id) {
    super(who);
    this.id = id;
  }

  public String getId() {
    return id;
  }

  public HandlerList getHandlers() {
    return HANDLERS;
  }

  public static HandlerList getHandlerList() {
    return HANDLERS;
  }
}
