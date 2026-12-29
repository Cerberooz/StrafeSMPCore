package cerberooz.cerberooz.strafeSMPCore.team;

import java.sql.*;
import java.util.*;

/** SQL-only benefit checkpoints and a command delivery journal. */
final class TeamBenefitsStore {
    record Progress(UUID team, double progress, long cycle) {}
    record Member(UUID player, UUID team, long joined, long cycle, double contribution, long rewarded) {}
    record Reward(UUID id, UUID player, String name, String command, long created, UUID completion) {
        Reward(UUID id, UUID player, String name, String command, long created) { this(id,player,name,command,created,id); }
    }
    record Loaded(List<Progress> progress, List<Member> members, List<String> review, Set<UUID> pendingPlayers, Map<UUID,Integer> storedCounts) {}
    record Checkpoint(List<Progress> progress, List<Member> members, List<Reward> rewards) {}

    static Loaded load(Connection db, boolean mysql) throws SQLException {
        String engine = mysql ? " ENGINE=InnoDB" : "";
        try (Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS team_benefit_progress(team_id VARCHAR(36) PRIMARY KEY,progress DOUBLE NOT NULL,cycle BIGINT NOT NULL,FOREIGN KEY(team_id) REFERENCES teams(id) ON DELETE CASCADE)" + engine);
            sql.execute("CREATE TABLE IF NOT EXISTS team_benefit_members(player_uuid VARCHAR(36) PRIMARY KEY,team_id VARCHAR(36),joined_at BIGINT NOT NULL,cycle BIGINT NOT NULL,contribution DOUBLE NOT NULL,last_reward BIGINT NOT NULL)" + engine);
            sql.execute("CREATE TABLE IF NOT EXISTS team_benefit_rewards(id VARCHAR(36) PRIMARY KEY,player_uuid VARCHAR(36) NOT NULL,player_name VARCHAR(16) NOT NULL,command_text MEDIUMTEXT NOT NULL,status VARCHAR(16) NOT NULL,created_at BIGINT NOT NULL,completion_id VARCHAR(36))" + engine);
            // Command execution and SQL cannot commit atomically. Never replay an uncertain execution.
            sql.executeUpdate("UPDATE team_benefit_rewards SET status='REVIEW' WHERE status='DISPATCHING'");
        }
        boolean hasCompletion;
        try(ResultSet columns=db.getMetaData().getColumns(db.getCatalog(),null,"team_benefit_rewards","completion_id")){hasCompletion=columns.next();}
        if(!hasCompletion)try(Statement sql=db.createStatement()) {
            sql.execute("ALTER TABLE team_benefit_rewards ADD COLUMN completion_id VARCHAR(36)");
            sql.executeUpdate("UPDATE team_benefit_rewards SET status='STORED' WHERE status='PENDING'");
        }
        try(Statement sql=db.createStatement()){sql.executeUpdate("UPDATE team_benefit_rewards SET completion_id=id WHERE completion_id IS NULL");}
        ensureIndex(db,"idx_team_benefit_delivery","player_uuid,status,created_at");
        ensureIndex(db,"idx_team_benefit_cleanup","status,created_at");
        List<Progress> progress = new ArrayList<>(); List<Member> members = new ArrayList<>(); List<String> review = new ArrayList<>();
        try (Statement sql = db.createStatement(); ResultSet rows = sql.executeQuery("SELECT * FROM team_benefit_progress")) {
            while (rows.next()) progress.add(new Progress(UUID.fromString(rows.getString("team_id")), rows.getDouble("progress"), rows.getLong("cycle")));
        }
        Map<UUID, Member> saved = new HashMap<>();
        try (Statement sql = db.createStatement(); ResultSet rows = sql.executeQuery("SELECT * FROM team_benefit_members")) {
            while (rows.next()) {
                String team = rows.getString("team_id"); UUID player = UUID.fromString(rows.getString("player_uuid"));
                saved.put(player, new Member(player, team == null ? null : UUID.fromString(team), rows.getLong("joined_at"), rows.getLong("cycle"), rows.getDouble("contribution"), rows.getLong("last_reward")));
            }
        }
        // Membership timestamps are authoritative even if the server stopped between checkpoints.
        Set<UUID> current = new HashSet<>();
        try (Statement sql = db.createStatement(); ResultSet rows = sql.executeQuery("SELECT player_uuid,team_id,joined_at FROM team_members")) {
            while (rows.next()) {
                UUID player = UUID.fromString(rows.getString(1)), team = UUID.fromString(rows.getString(2)); long joined = rows.getLong(3);
                Member old = saved.get(player); current.add(player);
                if (old != null && team.equals(old.team()) && joined == old.joined()) members.add(old);
                else members.add(new Member(player, team, joined, -1, 0, old == null ? 0 : old.rewarded()));
            }
        }
        for (Member old : saved.values()) if (!current.contains(old.player())) members.add(new Member(old.player(), null, 0, -1, 0, old.rewarded()));
        try (Statement sql = db.createStatement(); ResultSet rows = sql.executeQuery("SELECT id FROM team_benefit_rewards WHERE status='REVIEW'")) {
            while (rows.next()) review.add(rows.getString(1));
        }
        Set<UUID> pendingPlayers=new HashSet<>();
        try (Statement sql = db.createStatement(); ResultSet rows = sql.executeQuery("SELECT DISTINCT player_uuid FROM team_benefit_rewards WHERE status='PENDING'")) {
            while(rows.next())pendingPlayers.add(UUID.fromString(rows.getString(1)));
        }
        return new Loaded(progress, members, review, pendingPlayers, storedCounts(db,null));
    }

    static void save(Connection db, Checkpoint snapshot) throws SQLException {
        db.setAutoCommit(false);
        try {
            try (PreparedStatement update = db.prepareStatement("UPDATE team_benefit_progress SET progress=?,cycle=? WHERE team_id=?");
                 PreparedStatement insert = db.prepareStatement("INSERT INTO team_benefit_progress(team_id,progress,cycle) SELECT ?,?,? WHERE EXISTS(SELECT 1 FROM teams WHERE id=?) AND NOT EXISTS(SELECT 1 FROM team_benefit_progress WHERE team_id=?)")) {
                for (Progress state : snapshot.progress()) {
                    update.setDouble(1,state.progress()); update.setLong(2,state.cycle()); update.setString(3,state.team().toString()); update.addBatch();
                    insert.setString(1,state.team().toString()); insert.setDouble(2,state.progress()); insert.setLong(3,state.cycle()); insert.setString(4,state.team().toString()); insert.setString(5,state.team().toString()); insert.addBatch();
                }
                update.executeBatch(); insert.executeBatch();
            }
            try (PreparedStatement update = db.prepareStatement("UPDATE team_benefit_members SET team_id=?,joined_at=?,cycle=?,contribution=?,last_reward=? WHERE player_uuid=?");
                 PreparedStatement insert = db.prepareStatement("INSERT INTO team_benefit_members(team_id,joined_at,cycle,contribution,last_reward,player_uuid) SELECT ?,?,?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM team_benefit_members WHERE player_uuid=?)")) {
                for (Member member : snapshot.members()) {
                    for (PreparedStatement sql : List.of(update,insert)) {
                        sql.setString(1,member.team()==null?null:member.team().toString()); sql.setLong(2,member.joined()); sql.setLong(3,member.cycle()); sql.setDouble(4,member.contribution()); sql.setLong(5,member.rewarded()); sql.setString(6,member.player().toString());
                    }
                    update.addBatch(); insert.setString(7,member.player().toString()); insert.addBatch();
                }
                update.executeBatch(); insert.executeBatch();
            }
            try (PreparedStatement insert = db.prepareStatement("INSERT INTO team_benefit_rewards(id,player_uuid,player_name,command_text,status,created_at,completion_id) SELECT ?,?,?,?,'STORED',?,? WHERE NOT EXISTS(SELECT 1 FROM team_benefit_rewards WHERE id=?)")) {
                for (Reward reward : snapshot.rewards()) {
                    insert.setString(1,reward.id().toString()); insert.setString(2,reward.player().toString()); insert.setString(3,reward.name()); insert.setString(4,reward.command()); insert.setLong(5,reward.created()); insert.setString(6,reward.completion().toString()); insert.setString(7,reward.id().toString()); insert.addBatch();
                }
                insert.executeBatch();
            }
            db.commit();
        } catch (SQLException error) { db.rollback(); throw error; }
    }

    static Map<UUID,Integer> storedCounts(Connection db,Collection<UUID> players)throws SQLException {
        if(players!=null&&players.isEmpty())return Map.of();
        String filter=players==null?"":" AND player_uuid IN ("+String.join(",",Collections.nCopies(players.size(),"?"))+")";
        Map<UUID,Integer> counts=new HashMap<>();
        try(var sql=db.prepareStatement("SELECT player_uuid,COUNT(DISTINCT completion_id) FROM team_benefit_rewards WHERE status='STORED'"+filter+" GROUP BY player_uuid")) {
            if(players!=null){int index=1;for(UUID player:players)sql.setString(index++,player.toString());}
            try(var rows=sql.executeQuery()){while(rows.next())counts.put(UUID.fromString(rows.getString(1)),rows.getInt(2));}
        }
        return counts;
    }

    static int requestClaim(Connection db,UUID player)throws SQLException {
        return requestClaim(db,player,null);
    }
    static int requestClaim(Connection db,UUID player,TeamRank required)throws SQLException {
        db.setAutoCommit(false);
        try {
            if(required!=null)try(var query=db.prepareStatement("SELECT t.team_rank FROM teams t JOIN team_members m ON m.team_id=t.id WHERE m.player_uuid=?")) {
                query.setString(1,player.toString());try(var rows=query.executeQuery()) {
                    if(!rows.next()||TeamRank.valueOf(rows.getString(1)).ordinal()<required.ordinal())throw new IllegalStateException("Team Key All unlocks at "+required.display()+".");
                }
            }
            int count=storedCounts(db,List.of(player)).getOrDefault(player,0);
            try(var sql=db.prepareStatement("UPDATE team_benefit_rewards SET status='PENDING' WHERE player_uuid=? AND status='STORED'")) {
                sql.setString(1,player.toString());sql.executeUpdate();
            }
            db.commit();return count;
        }catch(SQLException|RuntimeException failure){db.rollback();throw failure;}
    }

    static List<Reward> claim(Connection db, List<UUID> online) throws SQLException {
        if (online.isEmpty()) return List.of();
        db.setAutoCommit(false);
        try {
            List<Reward> found = new ArrayList<>(), claimed = new ArrayList<>();
            String placeholders = String.join(",", Collections.nCopies(online.size(), "?"));
            try (PreparedStatement query = db.prepareStatement("SELECT * FROM team_benefit_rewards WHERE player_uuid IN ("+placeholders+") AND status='PENDING' ORDER BY created_at,id LIMIT 20")) {
                for (int i=0;i<online.size();i++) query.setString(i+1,online.get(i).toString());
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) found.add(new Reward(UUID.fromString(rows.getString("id")),UUID.fromString(rows.getString("player_uuid")),rows.getString("player_name"),rows.getString("command_text"),rows.getLong("created_at")));
                }
            }
            try (PreparedStatement update = db.prepareStatement("UPDATE team_benefit_rewards SET status='DISPATCHING' WHERE id=? AND status='PENDING'")) {
                for (Reward reward : found) { update.setString(1,reward.id().toString()); if (update.executeUpdate()==1) claimed.add(reward); }
            }
            db.commit(); return claimed;
        } catch (SQLException error) { db.rollback(); throw error; }
    }

    static void status(Connection db, UUID id, String status) throws SQLException {
        try (PreparedStatement update = db.prepareStatement("UPDATE team_benefit_rewards SET status=? WHERE id=? AND status='DISPATCHING'")) {
            update.setString(1,status); update.setString(2,id.toString()); update.executeUpdate();
        }
    }
    static void prune(Connection db,long before)throws SQLException {
        try(var sql=db.prepareStatement("DELETE FROM team_benefit_rewards WHERE status='DONE' AND created_at<?")) {sql.setLong(1,before);sql.executeUpdate();}
    }
    private static void ensureIndex(Connection db,String name,String columns)throws SQLException {
        try(ResultSet rows=db.getMetaData().getIndexInfo(db.getCatalog(),null,"team_benefit_rewards",false,false)) {
            while(rows.next())if(name.equalsIgnoreCase(rows.getString("INDEX_NAME")))return;
        }
        try(Statement sql=db.createStatement()){sql.execute("CREATE INDEX "+name+" ON team_benefit_rewards("+columns+")");}
    }
}
