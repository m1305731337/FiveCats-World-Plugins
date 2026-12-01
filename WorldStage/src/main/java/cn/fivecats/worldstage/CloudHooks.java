package cn.fivecats.worldstage;

import cn.fivecats.worldstage.play.CustomItemResolver;
import java.lang.reflect.Method;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.*;

/** Optional adapters against the public CloudItems and CloudForge interfaces. */
final class CloudHooks implements Listener {
    private final WorldStagePlugin host;
    private CustomItemResolver resolver;
    CloudHooks(WorldStagePlugin host){this.host=host;}
    String itemId(ItemStack item){return resolver==null?null:resolver.id(item);}
    void stop(){
        HandlerList.unregisterAll(this);
        if(resolver!=null)Bukkit.getServicesManager().unregister(CustomItemResolver.class,resolver);
        resolver=null;
    }
    void bind(){
        stop();Plugin items=Bukkit.getPluginManager().getPlugin("CloudItems");
        if(host.getConfig().getBoolean("hooks.clouditems",true)&&items!=null&&items.isEnabled()){
            try{
                Class<?> cls=items.getClass().getClassLoader().loadClass("dev.cloudplugins.items.api.CloudItemsApi");
                Object api=cls.getMethod("get").invoke(null);Method method=cls.getMethod("itemId",ItemStack.class);
                if(api!=null){resolver=stack->{try{return (String)method.invoke(api,stack);}catch(ReflectiveOperationException e){throw new IllegalStateException(e);}};
                    Bukkit.getServicesManager().register(CustomItemResolver.class,resolver,host,ServicePriority.Normal);}
            }catch(ReflectiveOperationException|LinkageError e){host.getLogger().warning("CloudItems API："+e);}
        }
        Plugin forge=Bukkit.getPluginManager().getPlugin("CloudForge");
        if(!host.getConfig().getBoolean("hooks.cloudforge",true)||forge==null||!forge.isEnabled())return;
        try{
            register(forge,"ForgeSlotPlaceEvent","item",(p,value)->!host.mayObtain(p,(ItemStack)value));
            register(forge,"PlayerForgeAttemptEvent","recipeId",(p,value)->{
                var recipes=host.getConfig().getConfigurationSection("forge-recipes");
                if(recipes==null)return false;
                String tag=recipes.getString(value.toString());if(tag==null)return false;
                return host.stages().stream().limit(host.personal(p).number()).noneMatch(s->s.tags().contains(tag));
            });
        }catch(ReflectiveOperationException|LinkageError e){host.getLogger().warning("CloudForge API："+e);}
    }
    private void register(Plugin owner,String name,String getter,java.util.function.BiPredicate<Player,Object> blocked)throws ReflectiveOperationException {
        var cls=owner.getClass().getClassLoader().loadClass("dev.cloudplugins.forge.api."+name).asSubclass(Event.class);
        Method accessor=cls.getMethod(getter);
        Bukkit.getPluginManager().registerEvent(cls,this,EventPriority.HIGH,(ignored,event)->{
            if(!cls.isInstance(event)||!(event instanceof PlayerEvent pe)||!(event instanceof Cancellable gate))return;
            Player player=pe.getPlayer();
            if(!host.controls(player.getWorld())||player.getGameMode()==GameMode.CREATIVE)return;
            try{if(blocked.test(player,accessor.invoke(event))){gate.setCancelled(true);player.sendMessage("这项锻造尚未解锁。");}}
            catch(ReflectiveOperationException e){throw new EventException(e);}
        },host,true);
    }
}

