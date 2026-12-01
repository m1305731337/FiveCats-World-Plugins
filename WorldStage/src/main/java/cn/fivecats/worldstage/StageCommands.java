package cn.fivecats.worldstage;

import java.util.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;

final class StageCommands implements CommandExecutor,TabCompleter {
    private final WorldStagePlugin host;
    private final Map<String,Confirmation> confirmations=new HashMap<>();
    private record Confirmation(String command,long expires,long revision){}
    private static final List<String> USER=List.of("status","altar","codex","donate","vote","history");
    private static final List<String> ADMIN=List.of("next","set","pause","resume","condition","border","structure","regen","boss","reload","season","debug","rewards","event","milestone");
    StageCommands(WorldStagePlugin host){this.host=host;}
    public boolean onCommand(CommandSender sender,Command command,String label,String[] args){
        try{
            if(!sender.hasPermission("worldstage.use"))return true;
            String sub=args.length==0?"status":args[0].toLowerCase(Locale.ROOT);
            if(!USER.contains(sub)){
                if(!sender.hasPermission("worldstage.admin")){sender.sendMessage("没有管理权限。");return true;}
                host.audit(sender,args);
            }
            switch(sub){
                case "status"->{
                    var s=host.current();
                    sender.sendMessage("赛季 "+host.state().season()+" · "+s.name()+" ("+s.id()+") · 等级上限 "+s.cap());
                    sender.sendMessage("阶段状态 "+host.state().phase()+(host.paused()?"（已暂停）":"")+" · 推进 "+WorldStagePlugin.fmt(host.percent())+"% · 兜底 "+(host.fallbackSeconds()<0?"关闭":host.fallbackSeconds()+" 秒"));
                    for(Condition c:s.conditions())sender.sendMessage(c.id()+"  "+WorldStagePlugin.fmt(host.progress(c.id()))+" / "+WorldStagePlugin.fmt(c.goal()));
                }
                case "donate"->{require(args.length==3,"/ws donate <coin|item> <数量>");host.donate(player(sender),args[1],Integer.parseInt(args[2]));}
                case "vote"->host.vote(player(sender));
                case "history"->{long season=host.state().season();host.async(c->Extras.recent(c,season),r->sender.sendMessage(r.isEmpty()?"本季暂无推进记录。":r));}
                case "pause","resume"->host.pause(sub.equals("pause"),sender);
                case "next","set"->{
                    int index;if(sub.equals("next")){require(args.length==1,"/ws next");index=host.stage()+1;}
                    else{require(args.length==2,"/ws set <阶段 ID 或序号>");index=host.stages().stream().filter(s->args[1].equals(s.id())||args[1].equals(String.valueOf(s.number()))).findFirst().orElseThrow(()->new IllegalArgumentException("未知阶段")).number();}
                    require(index<=host.stages().size()&&index!=host.stage(),"已经处于目标或最终阶段。");
                    if(confirm(sender,args))host.changeTo(index,false,sender);
                }
                case "season"->{
                    if(args.length==2&&args[1].equalsIgnoreCase("reset")){if(confirm(sender,args))host.changeTo(1,true,sender);}
                    else if(args.length==3&&args[1].equalsIgnoreCase("restore")){if(confirm(sender,args))host.restore(args[2],sender);}
                    else sender.sendMessage("/ws season reset | /ws season restore <快照 ID>");
                }
                case "rewards"->{
                    String action=args.length<2?"list":args[1].toLowerCase(Locale.ROOT);
                    require(action.equals("list")||(Set.of("ack","retry").contains(action)&&args.length==3),"/ws rewards list | ack|retry <流水号>");
                    if(!action.equals("list")&&!confirm(sender,args))return true;
                    String receipt=args.length==3?args[2]:"";
                    host.async(c->Rewards.reconcile(c,action,receipt),sender::sendMessage,err->sender.sendMessage(WorldStagePlugin.message(err)));
                }
                case "condition"->{
                    require(args.length==4,"/ws condition <id> <add|set> <数值>");
                    String id=args[1];require(host.current().conditions().stream().anyMatch(c->c.id().equals(id)),"没有此条件");
                    double value=Double.parseDouble(args[3]);require(Double.isFinite(value)&&value>=0,"需要非负有限数值");
                    boolean add=args[2].equalsIgnoreCase("add");require(add||args[2].equalsIgnoreCase("set"),"可用 add 或 set");
                    CoreState s=host.state();host.async(c->{if(add)host.store().add(c,s,id,value,null,"");else host.store().set(c,s,id,value);return true;},
                        ok->{sender.sendMessage("已写入条件 "+id);host.refresh();},e->sender.sendMessage(WorldStagePlugin.message(e)));
                }
                case "reload"->{host.reloadAll();sender.sendMessage("WorldStage 配置已重新载入。");}
                case "debug"->{
                    sender.sendMessage("调试日志 "+host.toggleDebug()+"，TPS "+WorldStagePlugin.fmt(org.bukkit.Bukkit.getTPS()[0]));
                    host.worldModule().command(sender,new String[]{"worlddebug"});
                    host.async(Extras::unresolved,rows->{if(!rows.isEmpty())sender.sendMessage("待核对捐献流水\n"+String.join("\n",rows));});
                }
                default->{if(!host.playModule().command(sender,args)&&!host.worldModule().command(sender,args))sender.sendMessage("可用命令 "+String.join(", ",onTabComplete(sender,command,label,new String[]{""})));}
            }
        }catch(Exception ex){sender.sendMessage("WorldStage 操作失败："+WorldStagePlugin.message(ex));if(args.length>0&&args[0].equalsIgnoreCase("reload"))host.getLogger().warning("配置重载失败："+WorldStagePlugin.message(ex));}
        return true;
    }
    private static Player player(CommandSender s){if(s instanceof Player p)return p;throw new IllegalArgumentException("这项操作需要玩家执行。");}
    private static void require(boolean ok,String msg){if(!ok)throw new IllegalArgumentException(msg);}
    private boolean confirm(CommandSender s,String[] args){
        long now=System.currentTimeMillis();String key=s instanceof Player p?p.getUniqueId().toString():s.getName();
        String cmd=String.join(" ",args);Confirmation old=confirmations.remove(key);long rev=host.state().revision();
        if(old!=null&&old.revision()==rev&&old.expires()>=now&&old.command().equals(cmd))return true;
        confirmations.put(key,new Confirmation(cmd,now+host.settings().confirm()*1000L,rev));
        s.sendMessage("请在 "+host.settings().confirm()+" 秒内重复输入 /ws "+cmd+" 确认。");return false;
    }
    public List<String> onTabComplete(CommandSender s,Command cmd,String alias,String[] a){
        List<String> opts=new ArrayList<>();boolean admin=s.hasPermission("worldstage.admin");
        if(a.length==1){opts.addAll(USER);if(admin)opts.addAll(ADMIN);}
        else if(a.length==2){
            if(a[0].equalsIgnoreCase("donate"))opts.addAll(List.of("coin","item"));
            if(admin)switch(a[0].toLowerCase(Locale.ROOT)){
                case "set"->host.stages().forEach(st->opts.add(st.id()));
                case "condition"->host.current().conditions().forEach(c->opts.add(c.id()));
                case "season"->opts.addAll(List.of("reset","restore"));
            }
        }else if(admin&&a.length==3&&a[0].equalsIgnoreCase("condition"))opts.addAll(List.of("add","set"));
        String typed=a[a.length-1].toLowerCase(Locale.ROOT);return opts.stream().filter(o->o.startsWith(typed)).toList();
    }
}
