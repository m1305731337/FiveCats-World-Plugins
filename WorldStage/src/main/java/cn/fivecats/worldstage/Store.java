package cn.fivecats.worldstage;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

/** Synchronous operations to be composed inside Database.submit, never on the game thread. */
public final class Store {
    public record View(Map<String,Double> progress, Map<UUID,Double> donations,
                       Map<String,Double> leaders, int registered, Map<Integer,Integer> levels) {}
    private record Scope(long season, long entry) {}
    private record Column(String name,int type) {}
    private static final String STATE_COLUMNS = "season,stage,phase,started,due,paused_at,revision";
    private static final int PAGE_SIZE = 100;

    public Store(Database db) { Objects.requireNonNull(db); }

    public void init(Connection c) throws SQLException {
        boolean sqlite = sqlite(c);
        String blob = sqlite ? "BLOB" : "LONGBLOB";
        List<String> definitions = List.of(
            "ws_core (id INTEGER PRIMARY KEY, season BIGINT NOT NULL, stage INTEGER NOT NULL, phase VARCHAR(12) NOT NULL, started BIGINT NOT NULL, due BIGINT NOT NULL, paused_at BIGINT NOT NULL, revision BIGINT NOT NULL, entry_id BIGINT NOT NULL, entry_rev BIGINT NOT NULL)",
            "ws_progress (season BIGINT NOT NULL, entry_id BIGINT NOT NULL, condition_id VARCHAR(160) NOT NULL, value_num DOUBLE NOT NULL, PRIMARY KEY (season,entry_id,condition_id))",
            "ws_players (player_id CHAR(36) PRIMARY KEY, player_name VARCHAR(64) NOT NULL, level_num INTEGER NOT NULL)",
            "ws_contributions (season BIGINT NOT NULL, entry_id BIGINT NOT NULL, player_id CHAR(36) NOT NULL, player_name VARCHAR(64) NOT NULL, value_num DOUBLE NOT NULL, PRIMARY KEY (season,entry_id,player_id))",
            "ws_donations (receipt VARCHAR(160) PRIMARY KEY, season BIGINT NOT NULL, entry_id BIGINT NOT NULL, player_id CHAR(36) NOT NULL, player_name VARCHAR(64) NOT NULL, condition_id VARCHAR(160) NOT NULL, amount DOUBLE NOT NULL, created_at BIGINT NOT NULL)",
            "ws_claims (season BIGINT NOT NULL, event_key VARCHAR(256) NOT NULL, player_id CHAR(36) NOT NULL, created_at BIGINT NOT NULL, PRIMARY KEY(season,event_key,player_id))",
            "ws_audit (audit_id CHAR(36) PRIMARY KEY, created_at BIGINT NOT NULL, actor VARCHAR(128) NOT NULL, action_text TEXT NOT NULL)",
            "ws_storage_snapshots (snapshot_id CHAR(36) PRIMARY KEY, created_at BIGINT NOT NULL)",
            "ws_storage_layout (snapshot_id CHAR(36) NOT NULL, table_name VARCHAR(128) NOT NULL, schema_data " + blob + " NOT NULL, PRIMARY KEY(snapshot_id,table_name))",
            "ws_storage_rows (snapshot_id CHAR(36) NOT NULL, table_name VARCHAR(128) NOT NULL, row_num BIGINT NOT NULL, row_data " + blob + " NOT NULL, PRIMARY KEY(snapshot_id,table_name,row_num))"
        );
        try (Statement s = c.createStatement()) {
            for (String definition : definitions) s.executeUpdate("CREATE TABLE IF NOT EXISTS " + definition);
        }
        exec(c, (sqlite ? "INSERT OR IGNORE" : "INSERT IGNORE") + " INTO ws_core (id," + STATE_COLUMNS + ",entry_id,entry_rev) VALUES(1,1,1,'ACTIVE',?,0,0,0,1,0)", System.currentTimeMillis());
    }

    public CoreState read(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT " + STATE_COLUMNS + " FROM ws_core WHERE id=1")) {
            if (!r.next()) throw new SQLException("缺少世界阶段初始记录");
            return new CoreState(r.getLong(1),r.getInt(2),r.getString(3),r.getLong(4),r.getLong(5),r.getLong(6),r.getLong(7));
        }
    }

    public boolean update(Connection c, CoreState expected, CoreState next) throws SQLException {
        if (next.revision() != Math.addExact(expected.revision(),1)) throw new IllegalArgumentException("每次阶段状态修改需 revision + 1");
        boolean entering = expected.season() != next.season() || expected.stage() != next.stage();
        String extra = entering ? ",entry_id=entry_id+1,entry_rev=?" : "";
        List<Object> args = new ArrayList<>(List.of(next.season(), next.stage(), next.phase(), next.started(), next.due(), next.pausedAt(), next.revision()));
        if (entering) args.add(next.revision());
        Collections.addAll(args,expected.season(),expected.stage(),expected.revision());
        boolean changed = exec(c,"UPDATE ws_core SET season=?,stage=?,phase=?,started=?,due=?,paused_at=?,revision=?" + extra
                + " WHERE id=1 AND season=? AND stage=? AND revision=?",args.toArray()) == 1;
        return changed;
    }

    private Scope scope(Connection c, CoreState expected) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT season,stage,entry_id,entry_rev,revision FROM ws_core WHERE id=1")) {
            if (!r.next() || r.getLong(1) != expected.season() || r.getInt(2) != expected.stage()
                    || expected.revision() < r.getLong(4) || expected.revision() > r.getLong(5)) {
                throw new SQLException("本次操作的阶段已经切换，请刷新后重试", "40001");
            }
            return new Scope(r.getLong(1),r.getLong(3));
        }
    }

    public void add(Connection c, CoreState state, String id, double amount, UUID player, String name) throws SQLException {
        amount(amount); check(id,160);
        Scope scope = scope(c,state);
        increase(c,scope,id,amount);
        if (player != null) contribute(c,scope,player,name,amount);
    }

    long activeEntry(Connection c) throws SQLException {
        try(var s=c.createStatement();var r=s.executeQuery("SELECT entry_id FROM ws_core WHERE id=1")){r.next();return r.getLong(1);}
    }
    /** Replay a previously observed event into its original entry even if a peer has advanced. */
    void deliverMetric(Connection c,long season,long entry,int stage,String key,double value,UUID player,String name) throws SQLException {
        amount(value);check(key,160);
        if(entry<1||stage<1||season<1)throw new SQLException("非法的进度流水阶段");
        Scope scope=new Scope(season,entry);increase(c,scope,key,value);
        if(player!=null)contribute(c,scope,player,name,value);
    }
    public void set(Connection c, CoreState state, String id, double value) throws SQLException {
        amount(value); check(id,160);
        Scope scope = scope(c,state);
        exec(c,"DELETE FROM ws_progress WHERE season=? AND entry_id=? AND condition_id=?",scope.season,scope.entry,id);
        exec(c,"INSERT INTO ws_progress (season,entry_id,condition_id,value_num) VALUES(?,?,?,?)",scope.season,scope.entry,id,value);
    }

    private void increase(Connection c, Scope scope, String id, double amount) throws SQLException {
        sum(c,"ws_progress","condition_id",id,scope,amount,null);
    }

    private void contribute(Connection c, Scope scope, UUID player, String name, double amount) throws SQLException {
        sum(c,"ws_contributions","player_id",player.toString(),scope,amount,Objects.requireNonNullElse(name,player.toString()));
    }

    private void sum(Connection c,String table,String column,String key,Scope scope,double value,String name) throws SQLException {
        String where = " WHERE season=? AND entry_id=? AND " + column + "=?";
        try (PreparedStatement ps = bind(c,"SELECT value_num FROM " + table + where,scope.season,scope.entry,key);
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                double total = rs.getDouble(1) + value;
                amount(total);
                if (name == null) exec(c,"UPDATE " + table + " SET value_num=?" + where,total,scope.season,scope.entry,key);
                else exec(c,"UPDATE " + table + " SET value_num=?, player_name=?" + where,total,check(name,64),scope.season,scope.entry,key);
                return;
            }
        }
        if (name == null) exec(c,"INSERT INTO ws_progress(season,entry_id,condition_id,value_num) VALUES (?,?,?,?)",scope.season,scope.entry,key,value);
        else exec(c,"INSERT INTO ws_contributions(season,entry_id,player_id,value_num,player_name) VALUES (?,?,?,?,?)",scope.season,scope.entry,key,value,check(name,64));
    }

    public boolean claim(Connection c, CoreState state, String key, UUID player) throws SQLException {
        Scope scope = scope(c,state);
        check(key,256);
        String uuid = Objects.requireNonNull(player,"领奖者 UUID").toString();
        if (exists(c,"SELECT 1 FROM ws_claims WHERE season=? AND event_key=? AND player_id=?",scope.season,key,uuid)) return false;
        exec(c,"INSERT INTO ws_claims(season,event_key,player_id,created_at) VALUES (?,?,?,?)",scope.season,key,uuid,System.currentTimeMillis());
        return true;
    }

    public void player(Connection c, UUID id, String name, int level) throws SQLException {
        if (level < 0) throw new IllegalArgumentException("等级不能小于零");
        check(name,64);
        String uuid = id.toString();
        if (exists(c,"SELECT 1 FROM ws_players WHERE player_id=?",uuid))
            exec(c,"UPDATE ws_players SET player_name=?,level_num=? WHERE player_id=?",name,level,uuid);
        else exec(c,"INSERT INTO ws_players(player_id,player_name,level_num) VALUES(?,?,?)",uuid,name,level);
    }

    public boolean received(Connection c,String receipt) throws SQLException {
        return exists(c,"SELECT 1 FROM ws_donations WHERE receipt=?",check(receipt,160));
    }

    public void donate(Connection c, CoreState state, UUID player, String name, String condition, double value, String receipt) throws SQLException {
        check(receipt,160); check(name,64); check(condition,160); amount(value);
        if (value <= 0) throw new IllegalArgumentException("捐献量必须大于零");
        try (PreparedStatement ps = bind(c,"SELECT season,player_id,condition_id,amount FROM ws_donations WHERE receipt=?",receipt); ResultSet r=ps.executeQuery()) {
            if (r.next()) {
                if (r.getLong(1) != state.season() || !player.toString().equals(r.getString(2))
                        || !condition.equals(r.getString(3)) || Double.compare(r.getDouble(4),value)!=0)
                    throw new SQLException("捐献回执与原交易内容不一致");
                return;
            }
        }
        Scope scope = scope(c,state);
        exec(c,"INSERT INTO ws_donations(receipt,season,entry_id,player_id,player_name,condition_id,amount,created_at) VALUES(?,?,?,?,?,?,?,?)",
            receipt,scope.season,scope.entry,player.toString(),name,condition,value,System.currentTimeMillis());
        increase(c,scope,condition,value);
        contribute(c,scope,player,name,value);
    }

    public View view(Connection c, CoreState state) throws SQLException {
        Scope scope = scope(c,state);
        Map<String,Double> progress = new LinkedHashMap<>();
        Map<UUID,Double> donations = new LinkedHashMap<>();
        Map<String,Double> leaders = new LinkedHashMap<>();
        Map<Integer,Integer> levels = new LinkedHashMap<>();
        try (PreparedStatement p = bind(c,"SELECT condition_id,value_num FROM ws_progress WHERE season=? AND entry_id=?",scope.season,scope.entry);
             ResultSet r = p.executeQuery()) {
            while (r.next()) progress.put(r.getString(1),r.getDouble(2));
        }
        String donationSql = "SELECT d.player_id,COALESCE(MAX(p.player_name),MAX(d.player_name)),SUM(d.amount) total "
            + "FROM ws_donations d LEFT JOIN ws_players p ON p.player_id=d.player_id WHERE d.season=? AND d.entry_id=? "
            + "GROUP BY d.player_id ORDER BY total DESC,d.player_id";
        try (PreparedStatement p = bind(c,donationSql,scope.season,scope.entry); ResultSet r = p.executeQuery()) {
            while (r.next()) {
                UUID uuid = UUID.fromString(r.getString(1));
                String name = r.getString(2);
                donations.put(uuid,r.getDouble(3));
                leaders.put(leaders.containsKey(name) ? name + " (" + uuid + ")" : name,r.getDouble(3));
            }
        }
        int registered = 0;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT level_num,COUNT(*) FROM ws_players GROUP BY level_num")) {
            while (r.next()) { levels.put(r.getInt(1),r.getInt(2)); registered = Math.addExact(registered,r.getInt(2)); }
        }
        return new View(Map.copyOf(progress),Collections.unmodifiableMap(donations),Collections.unmodifiableMap(leaders),registered,Map.copyOf(levels));
    }

    public Map<String,Double> pioneers(Connection c,CoreState state,int limit) throws SQLException {
        if (limit < 0) throw new IllegalArgumentException("榜单人数不能小于零");
        Scope scope=scope(c,state);
        Map<String,Double> ranks=new LinkedHashMap<>();
        try (PreparedStatement ps=bind(c,"SELECT player_id,player_name,value_num FROM ws_contributions WHERE season=? AND entry_id=? ORDER BY value_num DESC,player_id LIMIT ?",scope.season,scope.entry,limit);
             ResultSet r=ps.executeQuery()) {
            while (r.next()) {
                String name=r.getString(2);
                ranks.put(ranks.containsKey(name) ? name+" ("+r.getString(1)+")" : name,r.getDouble(3));
            }
        }
        return Collections.unmodifiableMap(ranks);
    }
    public void audit(Connection c, String who, String action) throws SQLException {
        exec(c,"INSERT INTO ws_audit(audit_id,created_at,actor,action_text) VALUES(?,?,?,?)",UUID.randomUUID().toString(),System.currentTimeMillis(),check(who,128),Objects.requireNonNull(action));
    }

    /** Clear module-owned season data; historical donations, claims and stage aggregates remain addressable. */
    public void clearWorldRecords(Connection c) throws SQLException {
        for (String table : tables(c)) if (table.startsWith("ws_world_")) exec(c,"DELETE FROM " + quote(table));
    }

    private static void amount(double v) {
        if (!Double.isFinite(v) || v < 0) throw new IllegalArgumentException("进度数值必须是非负有限值");
    }
    private static String check(String value,int n) {
        if (value == null || value.isBlank() || value.length() > n) throw new IllegalArgumentException("记录名称或标识为空或过长（上限 " + n + "）");
        return value;
    }
    private static boolean sqlite(Connection c) throws SQLException { return "SQLite".equalsIgnoreCase(c.getMetaData().getDatabaseProductName()); }
    private static PreparedStatement bind(Connection c,String sql,Object... args) throws SQLException {
        PreparedStatement p = c.prepareStatement(sql);
        try {
            for (int i=0; i<args.length; i++) p.setObject(i+1,args[i]);
            return p;
        } catch (SQLException e) { p.close(); throw e; }
    }
    private static int exec(Connection c,String sql,Object... args) throws SQLException {
        try (PreparedStatement p = bind(c,sql,args)) { return p.executeUpdate(); }
    }
    private static boolean exists(Connection c,String sql,Object... args) throws SQLException {
        try (PreparedStatement p = bind(c,sql,args); ResultSet rs = p.executeQuery()) { return rs.next(); }
    }
    private static String quote(String name) { return "`" + name.replace("`","``") + "`"; }

    private static List<String> tables(Connection c) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (ResultSet r = c.getMetaData().getTables(c.getCatalog(),null,"ws%",new String[]{"TABLE"})) {
            while (r.next()) {
                String name = r.getString("TABLE_NAME");
                if (name.startsWith("ws_") && !name.startsWith("ws_storage_")) tables.add(name);
            }
        }
        Collections.sort(tables);
        if (!tables.contains("ws_core")) throw new SQLException("无法枚举 WorldStage 自有数据表");
        return tables;
    }

    private static List<Column> columns(Connection c,String table) throws SQLException {
        try (Statement s=c.createStatement(); ResultSet r=s.executeQuery("SELECT * FROM " + quote(table) + " WHERE 1=0")) {
            ResultSetMetaData m = r.getMetaData();
            List<Column> columns = new ArrayList<>();
            for (int i=1;i<=m.getColumnCount();i++) columns.add(new Column(m.getColumnName(i),m.getColumnType(i)));
            return columns;
        }
    }

    private static byte[] schema(List<Column> columns) throws IOException {
        var bytes=new ByteArrayOutputStream();
        try (var out=new DataOutputStream(bytes)) {
            for (Column col : columns) {out.writeUTF(col.name()); out.writeInt(col.type());}
        }
        return bytes.toByteArray();
    }

    private static void writeBytes(DataOutputStream out,byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] encode(ResultSet row,int count) throws IOException,SQLException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(count);
            for (int i=1; i<=count; i++) {
                Object value=row.getObject(i);
                if (value==null) out.writeByte(0);
                else if (value instanceof byte[] b) {out.writeByte(1); writeBytes(out,b);}
                else if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
                    out.writeByte(2); out.writeLong(((Number)value).longValue());
                } else if (value instanceof Double || value instanceof Float) {
                    out.writeByte(3); out.writeDouble(((Number)value).doubleValue());
                } else if (value instanceof Boolean b) {out.writeByte(4); out.writeBoolean(b);}
                else {
                    // Includes exact BigDecimal and temporal text returned by the JDBC driver.
                    out.writeByte(5); writeBytes(out,value.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] readBytes(DataInputStream in) throws IOException {
        int size=in.readInt();
        if (size<0 || size>in.available()) throw new IOException("快照字段长度损坏");
        return in.readNBytes(size);
    }

    private static void decode(PreparedStatement dest,byte[] bytes,List<Column> columns) throws SQLException,IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (in.readInt()!=columns.size()) throw new IOException("快照行列数不匹配");
            for (int i=1; i<=columns.size(); i++) {
                switch (in.readByte()) {
                    case 0 -> dest.setNull(i,columns.get(i-1).type());
                    case 1 -> dest.setBytes(i,readBytes(in));
                    case 2 -> dest.setLong(i,in.readLong());
                    case 3 -> dest.setDouble(i,in.readDouble());
                    case 4 -> dest.setBoolean(i,in.readBoolean());
                    case 5 -> dest.setString(i,new String(readBytes(in),StandardCharsets.UTF_8));
                    default -> throw new IOException("快照行字段损坏");
                }
            }
            if (in.available()!=0) throw new IOException("快照行包含意外尾部数据");
        }
    }

    /** Transactional DML only. Database serialization covers module data using the same Database API. */
    public String backup(Connection c) throws SQLException,IOException {
        String token=UUID.randomUUID().toString();
        exec(c,"INSERT INTO ws_storage_snapshots(snapshot_id,created_at) VALUES(?,?)",token,System.currentTimeMillis());
        for (String table : tables(c)) {
            List<Column> columns=columns(c,table);
            exec(c,"INSERT INTO ws_storage_layout(snapshot_id,table_name,schema_data) VALUES(?,?,?)",token,table,schema(columns));
            try (PreparedStatement source=c.prepareStatement("SELECT * FROM " + quote(table));
                 PreparedStatement dest=c.prepareStatement("INSERT INTO ws_storage_rows(snapshot_id,table_name,row_num,row_data) VALUES(?,?,?,?)")) {
                source.setFetchSize(PAGE_SIZE);
                try (ResultSet rows=source.executeQuery()) {
                    long index=0;
                    while (rows.next()) {
                        dest.setString(1,token); dest.setString(2,table); dest.setLong(3,++index);
                        dest.setBytes(4,encode(rows,columns.size()));
                        dest.addBatch();
                        if (index % PAGE_SIZE == 0) dest.executeBatch();
                    }
                    dest.executeBatch();
                }
            }
        }
        return token;
    }

    public void restore(Connection c,String snapshot) throws SQLException,IOException {
        String token=UUID.fromString(snapshot).toString();
        if (!exists(c,"SELECT 1 FROM ws_storage_snapshots WHERE snapshot_id=?",token)) throw new SQLException("未找到赛季快照 " + token);
        List<String> tables=tables(c);
        Map<String,byte[]> layout=new TreeMap<>();
        try (PreparedStatement p=bind(c,"SELECT table_name,schema_data FROM ws_storage_layout WHERE snapshot_id=?",token);
             ResultSet r=p.executeQuery()) {
            while (r.next()) layout.put(r.getString(1),r.getBytes(2));
        }
        if (!layout.keySet().equals(new HashSet<>(tables))) throw new SQLException("快照和当前数据库表集合不一致");
        Map<String,List<Column>> columns=new TreeMap<>();
        for (String table : tables) {
            List<Column> cols=columns(c,table);
            if (!Arrays.equals(layout.get(table),schema(cols))) throw new SQLException("快照与当前表结构不一致 " + table);
            columns.put(table,cols);
        }
        long revision=read(c).revision();
        for (String table : tables) {
            if (table.equals("ws_audit")) continue; // The operator history must survive a rollback.
            exec(c,"DELETE FROM " + quote(table));
            List<Column> cols=columns.get(table);
            String names=String.join(",",cols.stream().map(col -> quote(col.name())).toList());
            String values=String.join(",",Collections.nCopies(cols.size(),"?"));
            try (PreparedStatement source=bind(c,"SELECT row_data FROM ws_storage_rows WHERE snapshot_id=? AND table_name=? ORDER BY row_num",token,table);
                 PreparedStatement dest=c.prepareStatement("INSERT INTO " + quote(table) + " (" + names + ") VALUES (" + values + ")")) {
                source.setFetchSize(PAGE_SIZE);
                try (ResultSet rows=source.executeQuery()) {
                    int pending=0;
                    while (rows.next()) {
                        decode(dest,rows.getBytes(1),cols);
                        dest.addBatch();
                        if (++pending==PAGE_SIZE) {dest.executeBatch(); pending=0;}
                    }
                    if (pending>0) dest.executeBatch();
                }
            }
        }
        long restored=Math.addExact(Math.max(revision,read(c).revision()),1);
        exec(c,"UPDATE ws_core SET revision=?,entry_rev=? WHERE id=1",restored,restored);
    }
}
