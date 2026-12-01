package cn.fivecats.worldstage;

import java.sql.*;
import java.util.*;
import static java.sql.Types.VARCHAR;

/** Supporting tables share Store's transaction and season snapshots. */
final class Extras {
    private Extras() {}
    static void init(Connection c) throws SQLException {
        try(var st=c.createStatement()){
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ws_timeline (season BIGINT NOT NULL, revision BIGINT NOT NULL, stage_id VARCHAR(64) NOT NULL, entered BIGINT NOT NULL, pioneers TEXT NOT NULL, PRIMARY KEY(season,revision))");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ws_runtime_epoch (id INTEGER PRIMARY KEY, token VARCHAR(40) NOT NULL)");
            try(var s=c.prepareStatement("INSERT INTO ws_runtime_epoch(id,token) SELECT 1,? WHERE NOT EXISTS (SELECT 1 FROM ws_runtime_epoch WHERE id=1)")){s.setString(1,UUID.randomUUID().toString());s.executeUpdate();}
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ws_escrow (receipt VARCHAR(40) PRIMARY KEY, season BIGINT NOT NULL, stage_num INTEGER NOT NULL, player_id VARCHAR(40) NOT NULL, kind VARCHAR(16) NOT NULL, target VARCHAR(96) NOT NULL, quantity INTEGER NOT NULL, status VARCHAR(24) NOT NULL, created BIGINT NOT NULL)");
        }
    }
    static void history(Connection c, CoreState state,Stage stage, String pioneers)throws SQLException{
        try(var s=c.prepareStatement("INSERT INTO ws_timeline (season,revision,stage_id,entered,pioneers) VALUES(?,?,?,?,?)")){
            s.setLong(1,state.season());s.setLong(2,state.revision());s.setString(3,stage.id());s.setLong(4,state.started());s.setString(5,pioneers);s.executeUpdate();
        }
    }
    static String epoch(Connection c)throws SQLException{
        try(var s=c.createStatement();var r=s.executeQuery("SELECT token FROM ws_runtime_epoch WHERE id=1")){r.next();return r.getString(1);}
    }
    static void rotate(Connection c,boolean restore)throws SQLException{
        try(var s=c.prepareStatement("UPDATE ws_runtime_epoch SET token=? WHERE id=1")){
            s.setString(1,(restore?"r-":"s-")+UUID.randomUUID());s.executeUpdate();
        }
    }
    static long entry(Connection c,long season) throws SQLException{
        try(var s=c.prepareStatement("SELECT MAX(revision) FROM ws_timeline WHERE season=?")){
            s.setLong(1,season);try(var rs=s.executeQuery()){rs.next();return rs.getLong(1);}
        }
    }
    static String recent(Connection c,long season)throws SQLException{
        try(var s=c.prepareStatement("SELECT stage_id,entered,pioneers FROM ws_timeline WHERE season=? ORDER BY revision DESC LIMIT 12")){
            s.setLong(1,season);var out=new ArrayList<String>();
            try(var rs=s.executeQuery()){while(rs.next())out.add(rs.getString(1)+"  "+java.time.Instant.ofEpochMilli(rs.getLong(2)).atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate()+"  "+rs.getString(3));}
            return String.join("\n",out);
        }
    }
    static void escrow(Connection c,String receipt,CoreState state,UUID id,String kind,String target,int amount)throws SQLException {
        try(var s=c.prepareStatement("INSERT INTO ws_escrow VALUES(?,?,?,?,?,?,?,?,?)")){
            s.setString(1,receipt);s.setLong(2,state.season());s.setInt(3,state.stage());s.setString(4,id.toString());s.setString(5,kind);s.setString(6,target);s.setInt(7,amount);s.setString(8,"RESERVED");s.setLong(9,System.currentTimeMillis());s.executeUpdate();
        }
    }
    static void escrowState(Connection c,String receipt,String status)throws SQLException {
        try(var s=c.prepareStatement("UPDATE ws_escrow SET status=? WHERE receipt=?")){
            s.setString(1,status);s.setString(2,receipt);s.executeUpdate();
        }
    }
    static List<String> unresolved(Connection c)throws SQLException {
        var result=new ArrayList<String>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT receipt, player_id, kind, quantity FROM ws_escrow WHERE status IN ('RESERVED','REVIEW') ORDER BY created DESC LIMIT 20")){
            while(r.next())result.add(r.getString(1)+" "+r.getString(2)+" "+r.getString(3)+" x"+r.getInt(4));
        }return result;
    }
}
