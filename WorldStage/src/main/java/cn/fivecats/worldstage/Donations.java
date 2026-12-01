package cn.fivecats.worldstage;

import cn.fivecats.worldstage.api.WorldStageApi.EconomyProvider;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import java.util.*;

final class Donations {
    private final WorldStagePlugin host;
    private final Map<UUID,Long> cooldown=new HashMap<>();
    private final Set<UUID> pending=new HashSet<>();
    Donations(WorldStagePlugin host){this.host=host;}
    void give(Player p,String input,int amount) {
        Settings s=host.settings();
        String kind=switch(input.toLowerCase(Locale.ROOT)){case "金币","coin","coins","money"->"coin";case "物品","item","items"->"item";default->"";};
        if(!host.controls(p.getWorld())||kind.isEmpty()||amount<s.minimum()||amount>s.maximum()){
            p.sendMessage("请在阶段世界使用 /ws donate <coin|item> <"+s.minimum()+"~"+s.maximum()+">");return;
        }
        UUID id=p.getUniqueId();long now=System.currentTimeMillis();
        if(pending.contains(id)||cooldown.getOrDefault(id,0L)>now){p.sendMessage("请稍候再捐献。");return;}
        var hand=p.getInventory().getItemInMainHand();
        String target=kind.equals("item")?hand.getType().name():"*";
        var condition=host.current().conditions().stream().filter(c->c.accepts(kind,target)).findFirst().orElse(null);
        if(condition==null){p.sendMessage("本阶段祭坛没有收集这项资源。");return;}
        if(kind.equals("item") && (hand.getType().isAir()||hand.getAmount()<amount)){p.sendMessage("主手物品数量不足。");return;}
        EconomyProvider economy=kind.equals("coin")?economy():null;
        if(kind.equals("coin")&&economy==null){p.sendMessage("当前没有可用的经济服务。");return;}
        String receipt=UUID.randomUUID().toString();CoreState scope=host.state();
        ItemStack sample=hand.clone();
        pending.add(id);cooldown.put(id,now+s.cooldown()*1000L);
        host.async(c->{Extras.escrow(c,receipt,scope,id,kind,target,amount);return true;},ok->{
            if(!p.isOnline()||!host.controls(p.getWorld())||host.state().revision()!=scope.revision()){cancel(receipt,id);return;}
            try {
                if(kind.equals("item")){
                    ItemStack live=p.getInventory().getItemInMainHand();
                    if(!live.isSimilar(sample)||live.getAmount()<amount){p.sendMessage("主手物品已改变，请重新捐献。");cancel(receipt,id);return;}
                    var rest=live.clone();rest.setAmount(live.getAmount()-amount);
                    p.getInventory().setItemInMainHand(rest.getAmount()==0?null:rest);
                    p.saveData();
                }else if(!economy.withdraw(p,amount)){p.sendMessage("扣款失败，请检查余额。");cancel(receipt,id);return;}
            }catch(Exception e){review(receipt,id,e);return;}
            String name=p.getName();
            host.async(c->{
                host.store().donate(c,scope,id,name,condition.id(),amount,receipt);
                Extras.escrowState(c,receipt,"CREDITED");
                return host.store().view(c,scope).donations().getOrDefault(id,0d);
            },total->{
                pending.remove(id);host.playModule().donationFeedback(p,target,amount,total,amount>=s.announce());
                for(var tier:s.rewards().entrySet())if(total>=tier.getKey())
                    host.once("donor:"+tier.getKey(),id,won->{if(won)host.commands(tier.getValue(),name);});
                host.refresh();
            },err->host.async(c->host.store().received(c,receipt),committed->{
                if(committed){pending.remove(id);host.refresh();return;}
                if(!p.isOnline()){review(receipt,id,err);return;}
                try {
                    if(kind.equals("item")){
                        var refund=sample.clone();refund.setAmount(amount);
                        if(p.getInventory().firstEmpty()<0&&!p.getInventory().getItemInMainHand().getType().isAir()){review(receipt,id,err);return;}
                        var excess=p.getInventory().addItem(refund);
                        if(!excess.isEmpty())throw new IllegalStateException("背包无法完整退款");
                        p.saveData();
                    }else if(!economy.deposit(p,amount)){review(receipt,id,err);return;}
                    p.sendMessage("登记失败，捐献已退回。");cancel(receipt,id);
                }catch(Exception ex){review(receipt,id,ex);}
            },ex->review(receipt,id,ex)));
        },err->{pending.remove(id);p.sendMessage("数据库未能预留捐献流水，请稍后重试。");host.error(err);});
    }
    private void cancel(String receipt,UUID id){pending.remove(id);host.async(c->{Extras.escrowState(c,receipt,"CLOSED");return true;},x->{});}
    private void review(String receipt,UUID id,Throwable err){
        pending.remove(id);host.getLogger().severe("需核对捐献流水 "+receipt+" 玩家 "+id);host.error(err);
        var player=Bukkit.getPlayer(id);if(player!=null)player.sendMessage("捐献等待核对，流水号 "+receipt);
        host.async(c->{Extras.escrowState(c,receipt,"REVIEW");return true;},x->{});
    }
    private EconomyProvider economy(){
        for(String id:host.settings().economyOrder()){
            if(id.equals("service")){var provider=Bukkit.getServicesManager().load(EconomyProvider.class);if(provider!=null)return provider;}
            if(id.equals("vault")&&Bukkit.getPluginManager().isPluginEnabled("Vault")){
                try{
                    var plugin=Bukkit.getPluginManager().getPlugin("Vault");
                    Class<?> api=plugin.getClass().getClassLoader().loadClass("net.milkbowl.vault.economy.Economy");
                    Object provider=Bukkit.getServicesManager().load(api);
                    if(provider!=null)return new EconomyProvider(){
                        private boolean transfer(String method,Player p,double value){
                            try{Object r=api.getMethod(method,OfflinePlayer.class,double.class).invoke(provider,p,value);
                                return (boolean) r.getClass().getMethod("transactionSuccess").invoke(r);}
                            catch(ReflectiveOperationException ex){throw new IllegalStateException(ex);}
                        }
                        public boolean withdraw(Player p,double v){return transfer("withdrawPlayer",p,v);}
                        public boolean deposit(Player p,double v){return transfer("depositPlayer",p,v);}
                    };
                }catch(ReflectiveOperationException ex){host.error(ex);}
            }
        }return null;
    }
}
