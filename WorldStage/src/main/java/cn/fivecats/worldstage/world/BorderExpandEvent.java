package cn.fivecats.worldstage.world;

import org.bukkit.World;
import org.bukkit.event.*;
public final class BorderExpandEvent extends Event {
    private static final HandlerList HANDLERS=new HandlerList();
    private final World world;private final double oldRadius,newRadius;private final int stage;
    public BorderExpandEvent(World world,double oldRadius,double newRadius,int stage){
        this.world=world;this.oldRadius=oldRadius;this.newRadius=newRadius;this.stage=stage;
    }
    public World world(){return world;} public double oldRadius(){return oldRadius;} public double newRadius(){return newRadius;} public int stage(){return stage;}
    public HandlerList getHandlers(){return HANDLERS;} public static HandlerList getHandlerList(){return HANDLERS;}
}
