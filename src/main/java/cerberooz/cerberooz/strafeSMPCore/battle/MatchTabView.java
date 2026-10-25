package cerberooz.cerberooz.strafeSMPCore.battle;

import java.util.List;
import java.util.UUID;

/** Immutable match data captured on the server thread; never reads Bukkit from TAB callbacks. */
public record MatchTabView(UUID matchId, boolean solo, Side first, Side second, List<Member> spectators,
                           Phase phase, long durationSeconds, long remainingSeconds, boolean spectator,
                           boolean firstSide, int ping, int online, double tps) {
    public MatchTabView { spectators = List.copyOf(spectators); }

    public enum Phase { PREPARING, ACTIVE, OVERTIME, LOOT }

    public record Side(UUID id, String name, int rank, int points, List<Member> members) {
        public Side { members = List.copyOf(members); }
    }

    public record Member(UUID id, String name, int rank, int points, boolean eliminated, boolean disconnected, int ping,
                         long disconnectSeconds) {
        public Member(UUID id, String name, int rank, int points, boolean eliminated, boolean disconnected, int ping) {
            this(id, name, rank, points, eliminated, disconnected, ping, -1);
        }
    }
}
