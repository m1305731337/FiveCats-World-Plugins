package cn.fivecats.worldstage.play;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

public final class PersonalStageChangeEvent extends PlayerEvent {
  private static final HandlerList HANDLERS = new HandlerList();
  private final int previous, current;

  public PersonalStageChangeEvent(Player who, int previous, int current) {
    super(who);
    this.previous = previous;
    this.current = current;
  }

  public int getPrevious() {
    return previous;
  }

  public int getCurrent() {
    return current;
  }

  public HandlerList getHandlers() {
    return HANDLERS;
  }

  public static HandlerList getHandlerList() {
    return HANDLERS;
  }
}
