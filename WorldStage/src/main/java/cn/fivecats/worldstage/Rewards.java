package cn.fivecats.worldstage;

import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import org.bukkit.Bukkit;

/** One independently recoverable intent per external command. Ambiguous RUNNING rows need reconciliation. */
final class Rewards {
    private final WorldStagePlugin host;
    private boolean busy;
    Rewards(WorldStagePlugin host){this.host=host;}
    static void schema(Connection c)throws SQLException{
        try(var st=c.createStatement()){
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ws_reward_intents (receipt VARCHAR(40) PRIMARY KEY, preceding VARCHAR(40) NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ws_storage_rewards (receipt VARCHAR(40) PRIMARY KEY,season BIGINT NOT NULL,server_id VARCHAR(64) NOT NULL,player_name VARCHAR(64) NOT NULL,command_text TEXT NOT NULL,created BIGINT NOT NULL,seq INTEGER NOT NULL,status VARCHAR(16) NOT NULL)");
        }
    }
    static void queue(Connection c,long season,String key,UUID player,String name,List<String> commands,String stage,String server)throws SQLException{
        String previous="";
        for(int i=0;i<commands.size();i++){
            String id=UUID.nameUUIDFromBytes((season+"/"+key+"/"+player+"/"+i).getBytes(StandardCharsets.UTF_8)).toString();
            boolean intended;
            try(var s=c.prepareStatement("SELECT 1 FROM ws_reward_intents WHERE receipt=?")){
                s.setString(1,id);try(var r=s.executeQuery()){intended=r.next();}
            }
            if(!intended)try(var s=c.prepareStatement("INSERT INTO ws_reward_intents VALUES(?,?)")){s.setString(1,id);s.setString(2,previous);s.executeUpdate();}
            previous=id;
            try(var ps=c.prepareStatement("SELECT 1 FROM ws_storage_rewards WHERE receipt=?")){
                ps.setString(1,id);try(var r=ps.executeQuery()){if(r.next())continue;}
            }
            String cmd=commands.get(i).replace("{stage_id}",stage).replace("{stage}",stage).replace("{player}",name).replace("{uuid}",player.toString());
            try(var s=c.prepareStatement("INSERT INTO ws_storage_rewards VALUES(?,?,?,?,?,?,?,?)")){
                s.setString(1,id);s.setLong(2,season);s.setString(3,server);s.setString(4,name);s.setString(5,cmd.startsWith("/")?cmd.substring(1):cmd);s.setLong(6,System.currentTimeMillis());s.setInt(7,i);s.setString(8,"PENDING");
                s.executeUpdate();
            }
        }
    }
    static void recoverSafe(Connection c,String server)throws SQLException{
        // This placeholder opts an idempotent provider into crash replay with the same receipt.
        try(var s=c.prepareStatement("UPDATE ws_storage_rewards SET status='PENDING' WHERE server_id=? AND status='RUNNING' AND command_text LIKE '%{receipt}%' AND receipt IN (SELECT receipt FROM ws_reward_intents)")){
            s.setString(1,server);s.executeUpdate();
        }
    }
    void pump(){
        if(busy||host.changingTimeline())return;busy=true;String epoch=host.epoch();long season=host.state().season();String server=host.settings().server();
        host.async(c->{
            try(var ps=c.prepareStatement("SELECT r.receipt,r.command_text FROM ws_storage_rewards r JOIN ws_reward_intents i ON i.receipt=r.receipt LEFT JOIN ws_storage_rewards prev ON prev.receipt=i.preceding WHERE r.season=? AND r.server_id=? AND r.status='PENDING' AND (i.preceding='' OR prev.status='DONE') ORDER BY r.created,r.seq LIMIT 1")){
                ps.setLong(1,season);ps.setString(2,server);try(var r=ps.executeQuery()){
                    if(!r.next())return Map.<String,String>of();String id=r.getString(1),cmd=r.getString(2);
                    set(c,id,"RUNNING");return Map.of(id,cmd);
                }
            }
        },rows->{
            if(rows.isEmpty()){busy=false;return;}
            var row=rows.entrySet().iterator().next();boolean success=false;
            boolean deferred=host.changingTimeline()||!epoch.equals(host.epoch())||season!=host.state().season();
            if(!deferred){
                try{success=Bukkit.dispatchCommand(Bukkit.getConsoleSender(),row.getValue().replace("{receipt}",row.getKey()));}catch(RuntimeException e){host.error(e);}
            }
            String status=success?"DONE":deferred?"PENDING":"REVIEW";
            host.async(c->{set(c,row.getKey(),status);return true;},ok->{busy=false;pump();},err->{busy=false;host.error(err);});
        },err->{busy=false;host.error(err);});
    }
    static void set(Connection c,String id,String status)throws SQLException{
        try(var s=c.prepareStatement("UPDATE ws_storage_rewards SET status=? WHERE receipt=?")){s.setString(1,status);s.setString(2,id);s.executeUpdate();}
    }
    static String reconcile(Connection c,String action,String id)throws SQLException{
        if(action.equals("list")){
            var rows=new ArrayList<String>();
            try(var st=c.createStatement();var r=st.executeQuery("SELECT receipt,server_id,player_name,status FROM ws_storage_rewards WHERE status IN ('REVIEW','RUNNING') AND receipt IN (SELECT receipt FROM ws_reward_intents) ORDER BY created LIMIT 30")){
                while(r.next())rows.add(r.getString(1)+" "+r.getString(2)+" "+r.getString(3)+" "+r.getString(4));}
            return rows.isEmpty()?"没有需要核对的发奖流水。":String.join("\n",rows);
        }
        try(var ps=c.prepareStatement("UPDATE ws_storage_rewards SET status=? WHERE receipt=? AND status IN ('REVIEW','RUNNING') AND receipt IN (SELECT receipt FROM ws_reward_intents)")){
            ps.setString(1,action.equals("retry")?"PENDING":"DONE");ps.setString(2,UUID.fromString(id).toString());
            return ps.executeUpdate()==1?"已处理发奖流水。":"没有匹配的待核对流水。";
        }
    }
}
