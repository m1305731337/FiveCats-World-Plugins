package cn.fivecats.worldstage;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

record Settings(List<Stage> stages, Set<String> worlds, String jdbc, String user, String passwordEnv,
                String server, int sync, int confirm, int votes, int minimum, int maximum,
                int cooldown, int announce, Map<Double,List<String>> rewards, boolean papi,
                boolean levelService, boolean vanillaLevel, List<String> economyOrder,
                int pioneers, List<String> pioneerCommands) {
    private static final Set<String> TYPES = Set.of("registered","level","online-hours","coin","item","kill","boss","structure","break","exploration","custom");
    static Settings load(File folder) throws Exception {
        File file = new File(folder, "config.yml");
        var y = yaml(file);
        List<String> worlds = y.getStringList("worlds");
        require(!worlds.isEmpty() && worlds.stream().noneMatch(String::isBlank), file,"worlds","至少指定一个世界");
        String mode = choice(y,file,"database.mode","sqlite","mysql");
        String jdbc = mode.equals("sqlite") ? "jdbc:sqlite:" + new File(folder,"worldstage.db").getAbsolutePath() : string(y,file,"database.url");
        require(mode.equals("sqlite") || jdbc.startsWith("jdbc:mysql:"), file,"database.url","需要 MySQL JDBC URL");
        String server = string(y,file,"server-id");
        require(server.matches("[A-Za-z0-9_.-]{1,40}"),file,"server-id","限 1~40 个英文字符、数字、点、横线、下划线");
        var stages = new ArrayList<Stage>();
        File[] files = new File(folder,"stages").listFiles((d,n)->n.endsWith(".yml"));
        require(files != null && files.length > 0,file,"stages","缺少阶段文件");
        Arrays.sort(files);
        Map<Integer,File> sources=new HashMap<>();
        for(File f : files) {
            Stage s = parse(f); stages.add(s);
            require(sources.put(s.number(),f)==null,f,"number","序号重复");
        }
        stages.sort(Comparator.comparingInt(Stage::number));
        var ids = new HashSet<String>();
        for(int i=0;i<stages.size();i++) {
            Stage s=stages.get(i);File f=sources.get(s.number());
            require(s.number()==i+1,f,"number","阶段从 1 起连续排序");
            require(ids.add(s.id()),f,"id","ID 重复");
            if(i>0) {
                Stage last=stages.get(i-1);
                require(s.cap()>last.cap(),f,"level-cap","等级上限必须递增");
                require(s.minLevel()>=last.minLevel(),f,"minimum-level","门槛须非递减");
                require(s.minLevel()<=last.cap(),f,"minimum-level","门槛超过上一阶段等级上限");
                require(s.radius()>=last.radius(),f,"radius","边界半径不能倒退");
            } else require(s.minLevel()==0,f,"minimum-level","首阶段门槛需为 0");
        }
        var rewards=new TreeMap<Double,List<String>>();
        var section=y.getConfigurationSection("donation.rewards");
        if(section!=null) for(String k:section.getKeys(false)) {
            double threshold=Double.parseDouble(k);
            require(Double.isFinite(threshold)&&threshold>0,file,"donation.rewards","非法捐献档位");
            rewards.put(threshold,List.copyOf(section.getStringList(k)));
        }
        int min=num(y,file,"donation.minimum",1), max=num(y,file,"donation.maximum",min);
        var order=y.getStringList("hooks.economy-order");
        require(order.stream().allMatch(s->Set.of("vault","service").contains(s)),file,"hooks.economy-order","可用 vault/service");
        return new Settings(List.copyOf(stages),Set.copyOf(worlds),jdbc,y.getString("database.user",""),
            y.getString("database.password-env","WORLDSTAGE_DB_PASSWORD"),server,num(y,file,"sync-seconds",1),
            num(y,file,"confirm-seconds",1),num(y,file,"vote-required",1),min,max,num(y,file,"donation.cooldown-seconds",0),
            num(y,file,"donation.announce-at",0),Map.copyOf(rewards),y.getBoolean("hooks.placeholderapi"),
            y.getBoolean("hooks.level-service"),y.getBoolean("hooks.vanilla-level"),List.copyOf(order),
            num(y,file,"ritual.pioneer-count",0),List.copyOf(y.getStringList("ritual.pioneer-commands")));
    }
    private static Stage parse(File f) throws Exception {
        var y=yaml(f);
        String id=string(y,f,"id");
        require(id.matches("[a-z0-9_-]{1,48}"),f,"id","非法 ID");
        Material icon=Material.matchMaterial(string(y,f,"icon"));
        require(icon!=null && icon.isItem(),f,"icon","未知物品材质");
        var conditions=new ArrayList<Condition>();
        var section=y.getConfigurationSection("conditions");
        if(section!=null) for(String key:section.getKeys(false)) {
            String path="conditions."+key;
            require(key.matches("[a-z0-9_-]{1,48}"),f,key,"非法条件 ID");
            String type=string(y,f,path+".type").toLowerCase(Locale.ROOT);
            require(TYPES.contains(type),f,key,"未知条件类型 "+type);
            String target=String.valueOf(y.get(path+".target","*"));
            double goal=y.getDouble(path+".goal",-1);
            require(Double.isFinite(goal)&&goal>0,f,key,"目标须为正数");
            if(type.equals("item")||type.equals("break")) {
                Material mat=Material.matchMaterial(target);
                require(mat!=null && (type.equals("item")?mat.isItem():mat.isBlock()),f,key,"非法方块或物品 "+target);
            }
            if(type.equals("level")) {
                boolean pct=target.endsWith("%");
                try { double v=Double.parseDouble(pct?target.substring(0,target.length()-1):target);
                    require(Double.isFinite(v)&&v>=0&&(!pct||v<=100),f,key,"非法等级门槛");
                } catch(NumberFormatException ex){require(false,f,key,"非法等级门槛");}
            }
            if(type.equals("kill")&&!target.equals("*")) {
                try {org.bukkit.entity.EntityType.valueOf(target.toUpperCase(Locale.ROOT));}
                catch(IllegalArgumentException ex){require(false,f,key,"未知生物 "+target);}
            }
            if(type.equals("exploration")) require(goal<=100,f,key,"探索率上限 100");
            conditions.add(new Condition(key,type,target,goal));
        }
        String logic=choice(y,f,"mode","ALL","ANY","N_OF_M");
        int required=switch(logic){case "ALL"->conditions.size();case "ANY"->1;default->num(y,f,"required",1);};
        require(conditions.isEmpty()||required<=conditions.size(),f,"required","数量超过条件数");
        var rules=new HashMap<String,String>();var rulesSection=y.getConfigurationSection("gamerules");
        if(rulesSection!=null) for(String k:rulesSection.getKeys(false)) {
            GameRule<?> r=GameRule.getByName(k);String value=String.valueOf(rulesSection.get(k));
            require(r!=null,f,k,"未知游戏规则");
            if(r.getType()==Boolean.class)require(Set.of("true","false").contains(value.toLowerCase(Locale.ROOT)),f,k,"需要布尔值");
            else try{Integer.parseInt(value);}catch(NumberFormatException ex){require(false,f,k,"需要整数");}
            rules.put(k,value);
        }
        String difficulty=y.getString("difficulty","");
        Difficulty diff=null;if(!difficulty.isBlank())try{diff=Difficulty.valueOf(difficulty.toUpperCase(Locale.ROOT));}catch(Exception ex){require(false,f,"difficulty","非法难度");}
        double radius=y.getDouble("radius",-1);
        require(Double.isFinite(radius)&&radius>=1&&radius<=29999984,f,"radius","超出边界可用范围");
        double days=y.getDouble("fallback-days",-1);
        require(Double.isFinite(days)&&days>=0&&days<=36500,f,"fallback-days","范围 0~36500");
        return new Stage(num(y,f,"number",1),id,string(y,f,"name"),icon,y.getString("description",""),
            num(y,f,"level-cap",1),num(y,f,"minimum-level",0),radius,y.getStringList("tags"),y.getBoolean("manual-entry"),
            Math.round(days*86400000),choice(y,f,"fallback-mode","DIRECT","VOTE"),num(y,f,"notice-seconds",0)*1000L,logic,
            required,conditions,rules,diff,y.getStringList("enter-commands"));
    }
    static YamlConfiguration yaml(File f) throws Exception {
        var y=new YamlConfiguration();try {y.load(f);}catch(Exception ex){throw new IOException(f.getName()+": "+ex.getMessage(),ex);}return y;
    }
    private static String string(YamlConfiguration y,File f,String key)throws Exception{
        String value=y.getString(key,"").trim();require(!value.isEmpty(),f,key,"值不能为空");return value;
    }
    private static String choice(YamlConfiguration y,File f,String key,String... values)throws Exception{
        String value=string(y,f,key);require(Arrays.asList(values).contains(value),f,key,"可选 "+Arrays.toString(values));return value;
    }
    private static int num(YamlConfiguration y,File f,String key,int min)throws Exception{
        require(y.isInt(key)&&y.getInt(key)>=min,f,key,"须为整数且 ≥ "+min);return y.getInt(key);
    }
    static void require(boolean ok, File f,String key,String why)throws IOException{
        if(ok)return;
        String leaf=key.substring(key.lastIndexOf('.')+1);
        List<String> lines=Files.readAllLines(f.toPath());
        for(int i=0;i<lines.size();i++) if(lines.get(i).stripLeading().startsWith(leaf+":")) throw new IOException(f.getName()+":"+(i+1)+" ["+key+"] "+why);
        throw new IOException(f.getName()+" ["+key+"] "+why);
    }
}

