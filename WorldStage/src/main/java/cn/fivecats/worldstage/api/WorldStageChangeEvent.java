package cn.fivecats.worldstage.api;

import cn.fivecats.worldstage.Stage;
import org.bukkit.event.*;

public abstract class WorldStageChangeEvent extends Event {
    private final Stage previous, current;
    protected WorldStageChangeEvent(Stage previous,Stage current){this.previous=previous;this.current=current;}
    public Stage getPrevious(){return previous;}
    public Stage getCurrent(){return current;}

    public static final class Pre extends WorldStageChangeEvent implements Cancellable {
        private static final HandlerList HANDLERS=new HandlerList();
        private boolean cancelled;
        public Pre(Stage previous,Stage current){super(previous,current);}
        public boolean isCancelled(){return cancelled;}
        public void setCancelled(boolean value){cancelled=value;}
        public HandlerList getHandlers(){return HANDLERS;}
        public static HandlerList getHandlerList(){return HANDLERS;}
    }
    public static final class Post extends WorldStageChangeEvent {
        private static final HandlerList HANDLERS=new HandlerList();
        public Post(Stage previous,Stage current){super(previous,current);}
        public HandlerList getHandlers(){return HANDLERS;}
        public static HandlerList getHandlerList(){return HANDLERS;}
    }
}

