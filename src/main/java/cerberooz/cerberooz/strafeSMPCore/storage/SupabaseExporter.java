package cerberooz.cerberooz.strafeSMPCore.storage;

import org.bukkit.configuration.file.FileConfiguration;

import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Reads a consistent primary-database snapshot, then appends it to Supabase PostgreSQL. */
public final class SupabaseExporter {
    private SupabaseExporter() {}

    public static Snapshot snapshot(Connection source, String kind) throws SQLException {
        boolean exportTeams = kind.equals("teams") || kind.equals("all");
        boolean exportPlayers = kind.equals("players") || kind.equals("all");
        UUID id = UUID.randomUUID();
        List<TeamRow> teams = exportTeams ? read(source, "SELECT id,name,prefix,owner_uuid,points,wins,losses,pvp_enabled,created_at FROM teams ORDER BY points DESC,name", rs -> new TeamRow(uuid(rs, 1), rs.getString(2), rs.getString(3), uuid(rs, 4), rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getBoolean(8), rs.getLong(9))) : List.of();
        List<MemberRow> members = exportTeams ? read(source, "SELECT player_uuid,team_id,role,joined_at FROM team_members ORDER BY team_id,role,player_uuid", rs -> new MemberRow(uuid(rs, 1), uuid(rs, 2), rs.getString(3), rs.getLong(4))) : List.of();
        List<TeamBattleRow> teamBattles = exportTeams ? read(source, "SELECT id,ranked,team_a,team_b,winner_team,started_at,ended_at,duration_seconds,battle_size,points_a,points_b FROM team_battles ORDER BY ended_at", rs -> new TeamBattleRow(uuid(rs, 1), rs.getBoolean(2), uuid(rs, 3), uuid(rs, 4), nullableUuid(rs, 5), rs.getLong(6), rs.getLong(7), rs.getInt(8), rs.getInt(9), rs.getInt(10), rs.getInt(11))) : List.of();
        List<PlayerRow> players = exportPlayers ? read(source, "SELECT player_uuid,points,wins,losses FROM player_points ORDER BY points DESC,player_uuid", rs -> new PlayerRow(uuid(rs, 1), rs.getInt(2), rs.getInt(3), rs.getInt(4))) : List.of();
        List<SoloBattleRow> soloBattles = exportPlayers ? read(source, "SELECT id,player_a,player_b,winner_uuid,started_at,ended_at,duration_seconds,points_a,points_b,ranked FROM solo_battles ORDER BY ended_at", rs -> new SoloBattleRow(uuid(rs, 1), uuid(rs, 2), uuid(rs, 3), nullableUuid(rs, 4), rs.getLong(5), rs.getLong(6), rs.getInt(7), rs.getInt(8), rs.getInt(9), rs.getBoolean(10))) : List.of();
        return new Snapshot(id, kind, teams, members, teamBattles, players, soloBattles);
    }

    public static ExportSummary upload(Snapshot snapshot, FileConfiguration config) throws Exception {
        String url = config.getString("supabase.jdbc-url", "").trim();
        String username = config.getString("supabase.username", "postgres");
        String password = config.getString("supabase.password", "");
        if (!url.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException("supabase.jdbc-url must be a PostgreSQL JDBC URL");
        if (!url.toLowerCase(Locale.ROOT).contains("sslmode=")) url += url.contains("?") ? "&sslmode=require" : "?sslmode=require";
        Properties properties = new Properties();
        properties.setProperty("user", username);
        properties.setProperty("password", password);
        properties.setProperty("connectTimeout", Integer.toString(Math.max(1, config.getInt("supabase.connect-timeout-seconds", 10))));
        properties.setProperty("socketTimeout", "60");

        try (Connection target = DriverManager.getConnection(url, properties)) {
            target.setAutoCommit(false);
            createSchema(target);
            insertTeams(target, snapshot);
            insertMembers(target, snapshot);
            insertTeamBattles(target, snapshot);
            insertPlayers(target, snapshot);
            insertSoloBattles(target, snapshot);
            try (PreparedStatement insert = target.prepareStatement("INSERT INTO public.strafesmp_exports(export_id,export_kind,exported_at,team_count,member_count,team_battle_count,player_count,solo_battle_count) VALUES(?,?,now(),?,?,?,?,?)")) {
                insert.setObject(1, snapshot.exportId); insert.setString(2, snapshot.kind); insert.setInt(3, snapshot.teams.size()); insert.setInt(4, snapshot.members.size()); insert.setInt(5, snapshot.teamBattles.size()); insert.setInt(6, snapshot.players.size()); insert.setInt(7, snapshot.soloBattles.size()); insert.executeUpdate();
            }
            target.commit();
        }
        return new ExportSummary(snapshot.exportId, snapshot.kind, snapshot.teams.size(), snapshot.members.size(), snapshot.teamBattles.size(), snapshot.players.size(), snapshot.soloBattles.size());
    }

    private static void insertTeams(Connection target, Snapshot snapshot) throws SQLException {
        batch(target, "INSERT INTO public.strafesmp_teams_archive(export_id,team_id,name,prefix,owner_uuid,points,wins,losses,pvp_enabled,created_at,rank_position) VALUES(?,?,?,?,?,?,?,?,?,?,?)", snapshot.teams, (ps, row, rank) -> {
            ps.setObject(1, snapshot.exportId); ps.setObject(2, row.id); ps.setString(3, row.name); ps.setString(4, row.prefix); ps.setObject(5, row.owner); ps.setInt(6, row.points); ps.setInt(7, row.wins); ps.setInt(8, row.losses); ps.setBoolean(9, row.pvp); setTimestamp(ps, 10, row.createdAt); ps.setInt(11, rank);
        });
    }

    private static void insertMembers(Connection target, Snapshot snapshot) throws SQLException {
        batch(target, "INSERT INTO public.strafesmp_team_members_archive(export_id,player_uuid,team_id,role,joined_at) VALUES(?,?,?,?,?)", snapshot.members, (ps, row, rank) -> {
            ps.setObject(1, snapshot.exportId); ps.setObject(2, row.player); ps.setObject(3, row.team); ps.setString(4, row.role); ps.setLong(5, row.joinedAt);
        });
    }

    private static void insertTeamBattles(Connection target, Snapshot snapshot) throws SQLException {
        batch(target, "INSERT INTO public.strafesmp_team_battles_archive(export_id,battle_id,ranked,team_a,team_b,winner_team,started_at,ended_at,duration_seconds,battle_size,points_a,points_b) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", snapshot.teamBattles, (ps, row, rank) -> {
            ps.setObject(1, snapshot.exportId); ps.setObject(2, row.id); ps.setBoolean(3, row.ranked); ps.setObject(4, row.teamA); ps.setObject(5, row.teamB); setNullableUuid(ps, 6, row.winner); setTimestamp(ps, 7, row.startedAt); setTimestamp(ps, 8, row.endedAt); ps.setInt(9, row.duration); ps.setInt(10, row.size); ps.setInt(11, row.pointsA); ps.setInt(12, row.pointsB);
        });
    }

    private static void insertPlayers(Connection target, Snapshot snapshot) throws SQLException {
        batch(target, "INSERT INTO public.strafesmp_players_archive(export_id,player_uuid,points,wins,losses,rank_position) VALUES(?,?,?,?,?,?)", snapshot.players, (ps, row, rank) -> {
            ps.setObject(1, snapshot.exportId); ps.setObject(2, row.id); ps.setInt(3, row.points); ps.setInt(4, row.wins); ps.setInt(5, row.losses); ps.setInt(6, rank);
        });
    }

    private static void insertSoloBattles(Connection target, Snapshot snapshot) throws SQLException {
        batch(target, "INSERT INTO public.strafesmp_solo_battles_archive(export_id,battle_id,player_a,player_b,winner_uuid,started_at,ended_at,duration_seconds,points_a,points_b,ranked) VALUES(?,?,?,?,?,?,?,?,?,?,?)", snapshot.soloBattles, (ps, row, rank) -> {
            ps.setObject(1, snapshot.exportId); ps.setObject(2, row.id); ps.setObject(3, row.playerA); ps.setObject(4, row.playerB); setNullableUuid(ps, 5, row.winner); setTimestamp(ps, 6, row.startedAt); setTimestamp(ps, 7, row.endedAt); ps.setInt(8, row.duration); ps.setInt(9, row.pointsA); ps.setInt(10, row.pointsB); ps.setBoolean(11, row.ranked);
        });
    }

    private static <T> void batch(Connection connection, String sql, List<T> rows, Binder<T> binder) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int rank = 0;
            for (T row : rows) {
                binder.bind(statement, row, ++rank);
                statement.addBatch();
                if (rank % 500 == 0) statement.executeBatch();
            }
            if (rank % 500 != 0) statement.executeBatch();
        }
    }

    private static <T> List<T> read(Connection source, String sql, RowReader<T> reader) throws SQLException {
        List<T> rows = new ArrayList<>();
        try (Statement statement = source.createStatement(); ResultSet rs = statement.executeQuery(sql)) { while (rs.next()) rows.add(reader.read(rs)); }
        return List.copyOf(rows);
    }

    private static UUID uuid(ResultSet rs, int index) throws SQLException { return UUID.fromString(rs.getString(index)); }
    private static UUID nullableUuid(ResultSet rs, int index) throws SQLException { String value = rs.getString(index); return value == null ? null : UUID.fromString(value); }
    private static void setNullableUuid(PreparedStatement ps, int index, UUID value) throws SQLException { if (value == null) ps.setNull(index, Types.OTHER); else ps.setObject(index, value); }
    private static void setTimestamp(PreparedStatement ps, int index, long epochMillis) throws SQLException { ps.setTimestamp(index, Timestamp.from(Instant.ofEpochMilli(epochMillis))); }

    private static void createSchema(Connection target) throws SQLException {
        String[] statements = {
            "CREATE TABLE IF NOT EXISTS public.strafesmp_exports(export_id uuid PRIMARY KEY,export_kind text NOT NULL,exported_at timestamptz NOT NULL,team_count integer NOT NULL,member_count integer NOT NULL,team_battle_count integer NOT NULL,player_count integer NOT NULL,solo_battle_count integer NOT NULL)",
            "CREATE TABLE IF NOT EXISTS public.strafesmp_teams_archive(export_id uuid NOT NULL,team_id uuid NOT NULL,name text NOT NULL,prefix text NOT NULL,owner_uuid uuid NOT NULL,points integer NOT NULL,wins integer NOT NULL,losses integer NOT NULL,pvp_enabled boolean NOT NULL,created_at timestamptz NOT NULL,rank_position integer NOT NULL,PRIMARY KEY(export_id,team_id))",
            "CREATE TABLE IF NOT EXISTS public.strafesmp_team_members_archive(export_id uuid NOT NULL,player_uuid uuid NOT NULL,team_id uuid NOT NULL,role text NOT NULL,joined_at bigint NOT NULL,PRIMARY KEY(export_id,player_uuid))",
            "CREATE TABLE IF NOT EXISTS public.strafesmp_team_battles_archive(export_id uuid NOT NULL,battle_id uuid NOT NULL,ranked boolean NOT NULL,team_a uuid NOT NULL,team_b uuid NOT NULL,winner_team uuid,started_at timestamptz NOT NULL,ended_at timestamptz NOT NULL,duration_seconds integer NOT NULL,battle_size integer NOT NULL,points_a integer NOT NULL,points_b integer NOT NULL,PRIMARY KEY(export_id,battle_id))",
            "CREATE TABLE IF NOT EXISTS public.strafesmp_players_archive(export_id uuid NOT NULL,player_uuid uuid NOT NULL,points integer NOT NULL,wins integer NOT NULL,losses integer NOT NULL,rank_position integer NOT NULL,PRIMARY KEY(export_id,player_uuid))",
            "CREATE TABLE IF NOT EXISTS public.strafesmp_solo_battles_archive(export_id uuid NOT NULL,battle_id uuid NOT NULL,player_a uuid NOT NULL,player_b uuid NOT NULL,winner_uuid uuid,started_at timestamptz NOT NULL,ended_at timestamptz NOT NULL,duration_seconds integer NOT NULL,points_a integer NOT NULL,points_b integer NOT NULL,ranked boolean NOT NULL,PRIMARY KEY(export_id,battle_id))",
            "CREATE INDEX IF NOT EXISTS strafesmp_exports_time_idx ON public.strafesmp_exports(exported_at DESC)",
            "CREATE INDEX IF NOT EXISTS strafesmp_team_archive_rank_idx ON public.strafesmp_teams_archive(export_id,rank_position)",
            "CREATE INDEX IF NOT EXISTS strafesmp_player_archive_rank_idx ON public.strafesmp_players_archive(export_id,rank_position)",
            "GRANT USAGE ON SCHEMA public TO anon,authenticated",
            "GRANT SELECT ON public.strafesmp_exports,public.strafesmp_teams_archive,public.strafesmp_team_members_archive,public.strafesmp_team_battles_archive,public.strafesmp_players_archive,public.strafesmp_solo_battles_archive TO anon,authenticated",
            "ALTER TABLE public.strafesmp_exports ENABLE ROW LEVEL SECURITY",
            "ALTER TABLE public.strafesmp_teams_archive ENABLE ROW LEVEL SECURITY",
            "ALTER TABLE public.strafesmp_team_members_archive ENABLE ROW LEVEL SECURITY",
            "ALTER TABLE public.strafesmp_team_battles_archive ENABLE ROW LEVEL SECURITY",
            "ALTER TABLE public.strafesmp_players_archive ENABLE ROW LEVEL SECURITY",
            "ALTER TABLE public.strafesmp_solo_battles_archive ENABLE ROW LEVEL SECURITY"
        };
        try (Statement statement = target.createStatement()) { for (String sql : statements) statement.execute(sql); }
        String[][] policies = {{"strafesmp_exports", "export_snapshots_read"}, {"strafesmp_teams_archive", "team_archives_read"}, {"strafesmp_team_members_archive", "member_archives_read"}, {"strafesmp_team_battles_archive", "team_battles_read"}, {"strafesmp_players_archive", "player_archives_read"}, {"strafesmp_solo_battles_archive", "solo_battles_read"}};
        try (Statement statement = target.createStatement()) {
            for (String[] policy : policies) {
                statement.execute("DROP POLICY IF EXISTS " + policy[1] + " ON public." + policy[0]);
                statement.execute("CREATE POLICY " + policy[1] + " ON public." + policy[0] + " FOR SELECT TO anon,authenticated USING (true)");
            }
        }
    }

    @FunctionalInterface private interface Binder<T> { void bind(PreparedStatement statement, T row, int rank) throws SQLException; }
    @FunctionalInterface private interface RowReader<T> { T read(ResultSet resultSet) throws SQLException; }

    public record Snapshot(UUID exportId, String kind, List<TeamRow> teams, List<MemberRow> members, List<TeamBattleRow> teamBattles, List<PlayerRow> players, List<SoloBattleRow> soloBattles) {}
    public record TeamRow(UUID id, String name, String prefix, UUID owner, int points, int wins, int losses, boolean pvp, long createdAt) {}
    public record MemberRow(UUID player, UUID team, String role, long joinedAt) {}
    public record TeamBattleRow(UUID id, boolean ranked, UUID teamA, UUID teamB, UUID winner, long startedAt, long endedAt, int duration, int size, int pointsA, int pointsB) {}
    public record PlayerRow(UUID id, int points, int wins, int losses) {}
    public record SoloBattleRow(UUID id, UUID playerA, UUID playerB, UUID winner, long startedAt, long endedAt, int duration, int pointsA, int pointsB, boolean ranked) {}
    public record ExportSummary(UUID exportId, String kind, int teams, int members, int teamBattles, int players, int soloBattles) {}
}
