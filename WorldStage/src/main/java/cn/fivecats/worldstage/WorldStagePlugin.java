package cn.fivecats.worldstage;

import cn.fivecats.worldstage.api.*;
import cn.fivecats.worldstage.play.PlayModule;
import cn.fivecats.worldstage.world.WorldModule;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

public final class WorldStagePlugin extends JavaPlugin implements WorldStageApi, Listener {
    private volatile Settings config;
    private volatile CoreState state;
    private Store.View view;
    private long entryToken,storageEntry;
    private String history="";
    private volatile Map<String,String> papiGlobal=Map.of();
    private volatile Map<UUID,Map<String,String>> papiPersonal=Map.of();
    public String history(){return history;}
    public long entryToken(){return entryToken;}
    public long seasonDaysLeft(){return play.seasonDaysLeft();}
    public String cachedPlaceholder(UUID player,String id){
        return player!=null&&papiPersonal.containsKey(player)?papiPersonal.get(player).getOrDefault(id,papiGlobal.get(id)):papiGlobal.get(id);
    }
    private void cachePlaceholders(){
        if(placeholders==null)return;
        var map=new HashMap<String,String>();
        for(String k:List.of("stage_id","stage_name","level_cap","progress_percent","fallback_days","border_radius","next_stage_name","season_days_left"))
            map.put(k,StagePlaceholders.resolve(this,null,k));
        for(Condition c:current().conditions())map.put("condition_"+c.id(),fmt(progress(c)));
        var byPlayer=new HashMap<UUID,Map<String,String>>();
        for(Player p:Bukkit.getOnlinePlayers())byPlayer.put(p.getUniqueId(),Map.of("personal_stage",personal(p).id(),"donate_total",fmt(donated(p.getUniqueId())),"donate_rank",String.valueOf(rank(p.getUniqueId()))));
        papiGlobal=Map.copyOf(map);papiPersonal=Map.copyOf(byPlayer);
    }
    private Database db;
    private Store storage;
    private WorldModule worlds;
    private PlayModule play;
    private Donations donations;
    private Rewards rewards;
    public void reward(String key,UUID id,String name,List<String> actions){
        if(actions.isEmpty())return;CoreState s=state;String stageId=current().id(),server=config.server();
        async(c->{Rewards.queue(c,s.season(),key,id,name,actions,stageId,server);return true;},ok->rewards.pump());
    }
    private MapsIntegration maps;
    private CloudHooks cloud;
    public String cloudItemId(ItemStack item){return cloud==null?null:cloud.itemId(item);}
    public void mapDiscovery(String site,Location at){maps.mark(site,at);}
    @EventHandler public void borderMarked(cn.fivecats.worldstage.world.BorderExpandEvent e){if(maps!=null)maps.invalidate();}
    private StageCommands commands;
    private StagePlaceholders placeholders;
    private boolean refreshing,changing,started,debug;
    private long nextSync,lastOnlineSample,conditionRetry;
    private final Map<MetricOutbox.Event,Double> pending=new HashMap<>();
    private MetricOutbox outbox;
    private Exploration exploration;
    private volatile String epoch;
    public String epoch(){return epoch;}
    public boolean matchesEpoch(java.sql.Connection c,String expected)throws java.sql.SQLException{return Extras.epoch(c).equals(expected);}
    private final Set<String> complete=new HashSet<>();
    private final Map<String,Long> reminders=new HashMap<>();
    private final Map<String,Double> lastProgress=new HashMap<>();
    private record Snapshot(CoreState state,Store.View view,long entry,String history,String epoch,long storageEntry){}
    private Snapshot snapshot(java.sql.Connection c) throws Exception {
        CoreState s=storage.read(c);
        return new Snapshot(s,storage.view(c,s),Extras.entry(c,s.season()),Extras.recent(c,s.season()),Extras.epoch(c),storage.activeEntry(c));
    }
    private static final String[] RESOURCES={"config.yml","ui.yml","mobs.yml","blocks.yml","structures.yml","messages.yml","events.yml","gameplay.yml"};
    private static final String[] EXAMPLES={"1_wood","2_stone","3_copper","4_iron","5_gold","6_end"};
    @Override public void onEnable(){
        try {
            for(String r:RESOURCES)if(!new File(getDataFolder(),r).exists())saveResource(r,false);
            if(!new File(getDataFolder(),"stages").exists())for(String s:EXAMPLES)saveResource("stages/"+s+".yml",false);
            config=Settings.load(getDataFolder());
            String env=System.getenv(config.passwordEnv());
            db=new Database(config.jdbc(),config.user(),env==null?"":env);
            storage=new Store(db);
            Snapshot init=db.submit(c->{storage.init(c);Extras.init(c);MapsIntegration.schema(c);Exploration.schema(c);MetricOutbox.schema(c);Rewards.schema(c);Rewards.recoverSafe(c,config.server());return snapshot(c);}).get(30,TimeUnit.SECONDS);
            state=init.state();view=init.view();history=init.history();entryToken=init.entry();epoch=init.epoch();storageEntry=init.storageEntry();validateState(state);outbox=new MetricOutbox(this);exploration=new Exploration(this);
            cloud=new CloudHooks(this);maps=new MapsIntegration(this);worlds=new WorldModule(this);play=new PlayModule(this);donations=new Donations(this);rewards=new Rewards(this);commands=new StageCommands(this);
            worlds.prepare().run();play.prepare().run();
            var pm=Bukkit.getPluginManager();
            pm.registerEvents(this,this);pm.registerEvents(exploration,this);pm.registerEvents(worlds,this);pm.registerEvents(play,this);
            Bukkit.getServicesManager().register(WorldStageApi.class,this,this,ServicePriority.Normal);
            getCommand("ws").setExecutor(commands);getCommand("ws").setTabCompleter(commands);
            started=true;
            // STARTUP allows structure listeners to observe spawn generation. Start world-side work after worlds and soft dependencies load.
            Bukkit.getScheduler().runTask(this,()->{
                try {
                    cloud.bind();worlds.start();play.start();maps.load();exploration.reset();outbox.retry();configurePlaceholders();cachePlaceholders();if(entryToken>0)announceEntry(state);
                    Bukkit.getOnlinePlayers().forEach(this::remember);
                    Bukkit.getWorlds().forEach(this::applyRules);
                    lastOnlineSample=System.currentTimeMillis();
                    Bukkit.getScheduler().runTaskTimer(this,this::tick,1,20);
                    getLogger().info("WorldStage ready: "+current().id()+" / "+config.worlds()+" / "+(config.jdbc().startsWith("jdbc:mysql")?"MySQL":"SQLite"));
                }catch(Exception ex){error(ex);Bukkit.getPluginManager().disablePlugin(this);}
            });
        }catch(Exception ex){getLogger().severe("WorldStage 初始化失败："+message(ex));Bukkit.getPluginManager().disablePlugin(this);}
    }
    @Override public void onDisable(){
        started=false;
        if(cloud!=null)cloud.stop();if(maps!=null)maps.sync(true);
        if(placeholders!=null)placeholders.unregister();
        if(play!=null)try{play.stop();}catch(Exception e){error(e);}
        if(worlds!=null)try{worlds.stop();}catch(Exception e){error(e);}
        if(db!=null){if(outbox!=null){flushMetrics();outbox.finish();}db.close();}
    }
    void reloadAll() throws Exception {
        var fresh=Settings.load(getDataFolder());
        if(!fresh.jdbc().equals(config.jdbc())||!fresh.server().equals(config.server())||!fresh.user().equals(config.user())||!fresh.passwordEnv().equals(config.passwordEnv()))
            throw new IllegalArgumentException("数据库连接和子服标识须停服切换");
        if(state.stage()>fresh.stages().size())throw new IllegalArgumentException("不能删除当前活动阶段");
        for(int i=0;i<state.stage();i++)if(!config.stages().get(i).id().equals(fresh.stages().get(i).id()))
            throw new IllegalArgumentException("已进入的阶段不能改 ID 或重排");
        preparing.set(fresh);
        Runnable a,b;
        try{a=worlds.prepare();b=play.prepare();}finally{preparing.remove();}
        config=fresh;a.run();b.run();
        reloadConfig();cloud.bind();exploration.reset();maps.invalidate();configurePlaceholders();Bukkit.getWorlds().forEach(this::applyRules);
        nextSync=0;refresh();
    }
    private final ThreadLocal<Settings> preparing=new ThreadLocal<>();
    private Settings active(){Settings staged=preparing.get();return staged==null?config:staged;}
    private void configurePlaceholders(){
        if(config.papi() && Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")){
            if(placeholders==null){placeholders=new StagePlaceholders(this);if(!placeholders.register()){placeholders=null;getLogger().warning("无法注册 ws PAPI expansion");}}
        }else if(placeholders!=null){placeholders.unregister();placeholders=null;}
    }
    public Database database(){return db;}
    Store store(){return storage;}
    Settings settings(){return active();}
    public CoreState state(){return state;}
    public int stage(){return state.stage();}
    public Stage current(){return stages().get(stage()-1);}
    public List<Stage> stages(){return active().stages();}
    public boolean controls(World w){return w!=null && controls(w.getName());}
    public boolean controls(String world){return active().worlds().contains(world);}
    public boolean externalLevel(){return (config.levelService()&&Bukkit.getServicesManager().load(LevelProvider.class)!=null)||hasLevelPlaceholder();}
    private boolean hasLevelPlaceholder(){return Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")&&!getConfig().getString("hooks.level-placeholder","").isBlank();}
    public int level(Player p){
        LevelProvider provider=config.levelService()?Bukkit.getServicesManager().load(LevelProvider.class):null;
        if(provider!=null)return Math.max(0,provider.level(p));
        if(hasLevelPlaceholder()) {
            String format=getConfig().getString("hooks.level-placeholder","");
            if(!format.contains("%ws_"))try{
                String number=me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(p,format).trim();
                return Math.max(0,Integer.parseInt(number));
            }catch(NumberFormatException ignored){/* The provider may still be starting. */}
        }
        return config.vanillaLevel()?p.getLevel():0;
    }
    public Stage personal(Player p){
        int level=level(p);var list=stages();
        for(int i=stage()-1;i>0;i--)if(level>=list.get(i).minLevel())return list.get(i);
        return list.getFirst();
    }
    public boolean mayObtain(Player p,ItemStack item){return play.allowed(p,item);}
    public WorldModule worldModule(){return worlds;}
    public PlayModule playModule(){return play;}
    public boolean paused(){return state.pausedAt()>0;}
    private long gameNow(){return paused()?state.pausedAt():System.currentTimeMillis();}
    public long fallbackSeconds(){return current().fallbackMillis()==0?-1:Math.max(0,(state.started()+current().fallbackMillis()-gameNow()+999)/1000);}
    public long noticeSeconds(){return state.phase().equals("NOTICE")?Math.max(0,(state.due()-gameNow()+999)/1000):-1;}
    public double donated(UUID id){return view.donations().getOrDefault(id,0d);}
    public Map<String,Double> leaders(){return view.leaders();}
    public int rank(UUID id){double total=donated(id);if(total<=0)return 0;return 1+(int)view.donations().values().stream().filter(v->v>total).count();}
    public double progress(String id){
        for(Condition c:current().conditions())if(c.id().equals(id))return progress(c);
        return view.progress().getOrDefault(id,0d);
    }
    private double progress(Condition c){
        double saved=view.progress().getOrDefault(c.id(),0d);
        return switch(c.type()){
            case "registered"->Math.max(saved,view.registered());
            case "level"->{
                String t=c.target();double threshold=t.endsWith("%")?current().cap()*Double.parseDouble(t.substring(0,t.length()-1))/100:Double.parseDouble(t);
                yield Math.max(saved,view.levels().entrySet().stream().filter(e->e.getKey()>=threshold).mapToInt(Map.Entry::getValue).sum());
            }
            case "custom"->{
                var provider=Bukkit.getServicesManager().load(ConditionProvider.class);
                yield provider==null?saved:Math.max(saved,provider.value(c.target(),current()));
            }
            default->saved;
        };
    }
    public double percent(){
        var conditions=current().conditions();if(conditions.isEmpty())return 0;
        return conditions.stream().mapToDouble(c->Math.min(1,Math.max(0,progress(c)/c.goal()))).sorted().skip(Math.max(0,conditions.size()-current().required())).average().orElse(0)*100;
    }
    public void record(String type,String target,double amount,UUID player){
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("record requires main thread");
        if(!Double.isFinite(amount)||amount<=0)return;
        if(debug)getLogger().info("progress "+type+"/"+target+" +"+amount);
        String name=player==null?"":Optional.ofNullable(Bukkit.getPlayer(player)).map(Player::getName).orElse(player.toString());
        for(Condition c:current().conditions())if(c.accepts(type,target))pending.merge(new MetricOutbox.Event(state,storageEntry,epoch,c.id(),player,name),amount,Double::sum);
    }
    private void flushMetrics(){
        if(pending.isEmpty())return;
        var batch=Map.copyOf(pending);pending.clear();outbox.offer(batch);
    }
    public void once(String key,UUID id,Consumer<Boolean> callback){
        CoreState s=state;async(c->storage.claim(c,s,key,id),callback);
    }
    public void donate(Player p,String kind,int amount){donations.give(p,kind,amount);}
    @EventHandler public void join(PlayerJoinEvent e){remember(e.getPlayer());}
    @EventHandler public void levelChanged(PlayerLevelChangeEvent e){remember(e.getPlayer());}
    private final Map<UUID,Integer> lastLevels=new HashMap<>();
    @EventHandler public void quit(PlayerQuitEvent e){lastLevels.remove(e.getPlayer().getUniqueId());}
    private void remember(Player p){UUID id=p.getUniqueId();String name=p.getName();int lv=level(p);lastLevels.put(id,lv);
        async(c->{storage.player(c,id,name,lv);return true;},x->{});
    }
    @EventHandler public void loaded(WorldLoadEvent e){applyRules(e.getWorld());}
    private void applyRules(World w){
        if(!controls(w))return;Stage s=current();if(s.difficulty()!=null)w.setDifficulty(s.difficulty());
        s.gamerules().forEach(w::setGameRuleValue);
    }
    private void tick(){
        long now=System.currentTimeMillis();
        if(now>=nextSync){
            double hours=Math.max(0,now-lastOnlineSample)/3600000d;
            lastOnlineSample=now;
            for(Player p:Bukkit.getOnlinePlayers())if(controls(p.getWorld())){
                record("online-hours","*",hours,p.getUniqueId());
                if(externalLevel() && lastLevels.getOrDefault(p.getUniqueId(),-1)!=level(p))remember(p);
            }
            flushMetrics();rewards.pump();outbox.retry();exploration.flush();maps.sync(false);refresh();nextSync=now+config.sync()*1000L;
        }
        if(!changing&&!paused()&&now>=conditionRetry)evaluate(now);
    }
    private void evaluate(long now){
        if(state.phase().equals("RITUAL")){ritual();return;}
        if(stage()>=stages().size()||stages().get(stage()).manualEntry())return;
        if(state.phase().equals("NOTICE")){if(now>=state.due())changeTo(stage()+1,false,null);return;}
        Stage s=current();long deadline=state.started()+s.fallbackMillis();
        boolean direct=s.fallbackMillis()>0&&s.fallbackMode().equals("DIRECT")&&now>=deadline-s.noticeMillis();
        boolean voted=s.fallbackMillis()>0&&now>=deadline&&s.fallbackMode().equals("VOTE")&&progress("_votes")>=config.votes();
        if(direct||voted||s.ready(this::progress)){
            CoreState old=state;
            long due=direct?Math.max(now,Math.min(now+s.noticeMillis(),deadline)):now+s.noticeMillis();
            modify(old,new CoreState(old.season(),stage(),"NOTICE",old.started(),due,0,old.revision()+1),null);
        }
    }
    void vote(Player p){
        if(!controls(p.getWorld())||paused()||!state.phase().equals("ACTIVE")||stage()>=stages().size()||stages().get(stage()).manualEntry()||!current().fallbackMode().equals("VOTE")||fallbackSeconds()!=0){
            p.sendMessage("当前没有开放推进投票。");return;}
        CoreState s=state;long voteEntry=entryToken;UUID id=p.getUniqueId();String name=p.getName();
        async(c->{if(!storage.claim(c,s,"vote:"+s.stage()+":"+voteEntry,id))return false;
            storage.add(c,s,"_votes",1,id,name);return true;},ok->{p.sendMessage(ok?"投票已登记。":"你已经投过票。");refresh();});
    }
    public void refresh(){
        if(refreshing||!started)return;refreshing=true;
        async(this::snapshot,
            snap->{refreshing=false;accept(snap);},err->{refreshing=false;error(err);});
    }
    private void validateState(CoreState s){
        if(s.stage()<1||s.stage()>stages().size())throw new IllegalStateException("数据库阶段超出本机配置 "+s.stage());
    }
    private void accept(Snapshot snap){
        CoreState old=state,n=snap.state();if(n.revision()<old.revision())return;
        try{validateState(n);}catch(Exception ex){error(ex);Bukkit.getPluginManager().disablePlugin(this);return;}
        boolean entered=n.stage()!=old.stage()||n.season()!=old.season()||snap.entry()!=entryToken;
        if(entered){conditionRetry=0;complete.clear();reminders.clear();lastProgress.clear();}
        boolean epochChanged=!epoch.equals(snap.epoch());epoch=snap.epoch();
        state=n;view=snap.view();history=snap.history();entryToken=snap.entry();storageEntry=snap.storageEntry();cachePlaceholders();
        if(epochChanged&&epoch.startsWith("r-")){
            worlds.reconcile();maps.load();exploration.reset();play.reloadAfterRestore();Bukkit.getWorlds().forEach(this::applyRules);
            if(entered){new WorldStageChangeEvent.Post(stages().get(old.stage()-1),current()).callEvent();new LevelCapChangeEvent(stages().get(old.stage()-1).cap(),current().cap()).callEvent();}
        }else if(entered){
            Stage before=stages().get(old.stage()-1),after=current();boolean reset=old.season()!=n.season();
            if(reset||epochChanged)maps.load();else maps.invalidate();
            exploration.reset();
            worlds.changed(old.stage(),n.stage(),reset);play.changed(old.stage(),n.stage(),reset);
            Bukkit.getWorlds().forEach(this::applyRules);
            new WorldStageChangeEvent.Post(before,after).callEvent();new LevelCapChangeEvent(before.cap(),after.cap()).callEvent();
            announceEntry(n);
        }else if(epochChanged){worlds.reconcile();maps.load();exploration.reset();play.reloadAfterRestore();}
        else if(!old.phase().equals(n.phase())&&n.phase().equals("NOTICE"))broadcast("世界即将进入下一个时代，倒计时 "+noticeSeconds()+" 秒。");
        for(Condition c:current().conditions())if(progress(c)>=c.goal()&&complete.add(c.id()))new StageConditionCompleteEvent(c.id(),stage()).callEvent();
        monitor();
    }
    private void announceEntry(CoreState n){
        reward("stage-entry:"+entryToken+":"+config.server(),new UUID(0,0),"",current().commands());
        once("entry:"+entryToken+":"+config.server(),new UUID(0,0),won->{
            if(won && state.stage()==n.stage() && state.season()==n.season()){broadcast("文明进入 "+stages().get(n.stage()-1).name());}
        });
    }
    private boolean ritualInFlight;
    private void ritual(){
        if(ritualInFlight)return;ritualInFlight=true;CoreState s=state;
        // Claim local effects on recovery as well. Then persist the end of the ceremony.
        async(c->storage.claim(c,s,"entry:"+entryToken+":"+config.server(),new UUID(0,0)),won->{
            ritualInFlight=false;if(state.revision()!=s.revision())return;
            if(won){broadcast("文明进入 "+current().name());}
            modify(s,new CoreState(s.season(),s.stage(),"ACTIVE",s.started(),0,s.pausedAt(),s.revision()+1),null);
        },err->{ritualInFlight=false;conditionRetry=System.currentTimeMillis()+5000;error(err);});
    }
    void pause(boolean pause,CommandSender sender){
        if(changing||pause==paused()){sender.sendMessage("当前状态没有变化。");return;}
        CoreState s=state;long now=System.currentTimeMillis(),delta=pause?0:now-s.pausedAt();
        modify(s,new CoreState(s.season(),s.stage(),s.phase(),s.started()+delta,s.due()==0?0:s.due()+delta,pause?now:0,s.revision()+1),sender);
    }
    private void modify(CoreState s,CoreState next,CommandSender sender){
        if(changing)return;changing=true;flushMetrics();
        async(c->{boolean ok=storage.update(c,s,next);return Map.entry(ok,snapshot(c));},r->{
            changing=false;accept(r.getValue());if(sender!=null)sender.sendMessage(r.getKey()?"阶段状态已更新。":"状态已由其他子服修改，请重试。");
        },err->{changing=false;conditionRetry=System.currentTimeMillis()+5000;error(err);if(sender!=null)sender.sendMessage("阶段状态写入失败。");});
    }
    void changeTo(int index,boolean reset,CommandSender sender){
        if(changing||index<1||index>stages().size()||(!reset&&index==stage())){if(sender!=null)sender.sendMessage("目标无效或已有推进正在执行。");return;}
        Stage from=current(),to=stages().get(index-1);
        if(!new WorldStageChangeEvent.Pre(from,to).callEvent()){conditionRetry=System.currentTimeMillis()+30000;if(sender!=null)sender.sendMessage("其他插件取消了阶段切换。");return;}
        changing=true;flushMetrics();CoreState s=state;
        var next=new CoreState(reset?s.season()+1:s.season(),index,"RITUAL",System.currentTimeMillis(),0,0,s.revision()+1);
        var gifts=List.copyOf(play.giftCommands());
        var players=new LinkedHashMap<UUID,String>();for(Player player:Bukkit.getOnlinePlayers())if(controls(player.getWorld()))players.put(player.getUniqueId(),player.getName());
        String origin=config.server();
        async(c->{
            if(!storage.read(c).equals(s))throw new IllegalStateException("另一子服已修改状态，请重试");
            List<String> top=List.copyOf(storage.pioneers(c,s,config.pioneers()).keySet());
            String backup=reset?storage.backup(c):"";
            if(!storage.update(c,s,next))throw new IllegalStateException("阶段已改变");
            if(reset){storage.clearWorldRecords(c);Extras.rotate(c,false);}
            Extras.history(c,next,to,String.join(", ",top));
            Rewards.queue(c,next.season(),"stage-entry:"+next.revision()+":"+origin,new UUID(0,0),"",to.commands(),to.id(),origin);
            if(!reset&&index>s.stage()){
                for(var player:players.entrySet())Rewards.queue(c,next.season(),"ritual-gifts:"+next.revision(),player.getKey(),player.getValue(),gifts,to.id(),origin);
                for(String name:top){UUID id=UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
                    Rewards.queue(c,next.season(),"pioneer:"+next.revision(),id,name,config.pioneerCommands(),to.id(),origin);}
            }
            return new Change(snapshot(c),backup,top);
        },result->{changing=false;accept(result.snapshot());
            rewards.pump();
            if(sender!=null)sender.sendMessage("阶段已切换至 "+to.name()+(reset?"；赛季快照 "+result.backup():""));
        },err->{changing=false;conditionRetry=System.currentTimeMillis()+5000;error(err);if(sender!=null)sender.sendMessage(message(err));});
    }
    private record Change(Snapshot snapshot,String backup,List<String> top){}
    void restore(String id,CommandSender sender){
        if(changing)return;changing=true;flushMetrics();
        async(c->{String before=storage.backup(c);storage.restore(c,id);Extras.rotate(c,true);return Map.entry(before,snapshot(c));},
            r->{changing=false;accept(r.getValue());sender.sendMessage("数据库快照已恢复；恢复前快照 "+r.getKey());},err->{changing=false;sender.sendMessage(message(err));});
    }
    private void monitor(){
        if(paused()||stage()>=stages().size()||!state.phase().equals("ACTIVE"))return;
        long now=System.currentTimeMillis(),remaining=fallbackSeconds();
        for(long hours:getConfig().getLongList("alerts.fallback-hours")){
            String key="fallback:"+hours;
            if(remaining>=0&&remaining<=hours*3600&&remaining>Math.max(0,hours*3600-config.sync()*2L)&&reminders.putIfAbsent(key,now)==null)broadcast("推进兜底剩余 "+hours+" 小时。");
        }
        long days=getConfig().getLong("alerts.stall-days",0);if(days<=0)return;
        for(Condition c:current().conditions()){
            double value=progress(c);Double last=lastProgress.put(c.id(),value);String key="stall:"+c.id();
            if(last==null||last!=value){reminders.put(key,now);continue;}
            if(value<c.goal()&&now-reminders.getOrDefault(key,now)>=days*86400000L){
                reminders.put(key,now);for(Player p:Bukkit.getOnlinePlayers())if(p.hasPermission("worldstage.admin"))p.sendMessage("阶段条件 "+c.id()+" 已有 "+days+" 天没有进展。");
            }
        }
    }
    void audit(CommandSender sender,String[] args){
        String who=sender.getName(),action=String.join(" ",args);
        async(c->{storage.audit(c,who,action);return true;},x->{});
        String line=Instant.now()+" "+who+" /ws "+action+System.lineSeparator();
        try{Files.writeString(new File(getDataFolder(),"admin-audit.log").toPath(),line,StandardCharsets.UTF_8,StandardOpenOption.CREATE,StandardOpenOption.APPEND);}catch(IOException ex){error(ex);}
    }
    public void broadcast(String line){Bukkit.broadcast(MiniMessage.miniMessage().deserialize(line));}
    public void commands(List<String> list,String name){for(String cmd:list)Bukkit.dispatchCommand(Bukkit.getConsoleSender(),cmd.replace("{player}",name).replace("{stage}",current().id()));}
    public <T> void async(Database.Work<T> job,Consumer<T> success){async(job,success,this::error);}
    public <T> void async(Database.Work<T> job,Consumer<T> success,Consumer<Throwable> failure){
        db.submit(job).whenComplete((v,err)->{if(!isEnabled())return;
            try{Bukkit.getScheduler().runTask(this,()->{if(err==null)success.accept(v);else failure.accept(err);});}
            catch(org.bukkit.plugin.IllegalPluginAccessException ignored){/* shutdown */}});
    }
    static String message(Throwable e){while(e.getCause()!=null)e=e.getCause();return Objects.toString(e.getMessage(),e.getClass().getSimpleName());}
    void error(Throwable e){getLogger().log(java.util.logging.Level.WARNING,message(e),e);}
    public static String fmt(double v){return String.format(Locale.ROOT,"%.2f",v).replaceAll("\\.00$","");}
    boolean changingTimeline(){return changing;}
    boolean toggleDebug(){return debug=!debug;}
}
