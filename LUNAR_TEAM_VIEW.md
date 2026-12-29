# Lunar Team View

Install Apollo-Bukkit on the SMP backend alongside the updated Core JAR, then fully restart.
Official downloads: https://lunarclient.dev/apollo/downloads
Verified API: Apollo-Bukkit 1.3.0. Core does not bundle Apollo or require it to start.
Enable Team View and Apollo Teams in Lunar Client; Core does not override player mod preferences.

Config (added automatically; existing settings are preserved):

```yaml
teams:
  lunar-team-view:
    enabled: true
```

Survival markers show online teammates in the same world; allies are excluded.
Active team matches show only living, entered players on the viewer's match side.
Solo matches, preparation, post-match, eliminated viewers and spectators have no markers.
Survival teammates cannot track players inside matches. Hidden players and cross-world players are excluded.

One synchronous task refreshes every 10 ticks using cached team/match state. Changes clear on the next refresh
(within 0.5 seconds at 20 TPS); logout/disable releases retained state, shutdown resets connected clients.
The integration makes no database, disk or HTTP requests during updates. It sends Apollo plugin messages
only to supported players; marker locations use cyan (#13E2DA). It does not modify scoreboard teams.

Run `gradlew verifyLunarTeamView verifyBattleFlows` explicitly for policy/cleanup regression checks.
Normal `build` remains packaging-only. Real Lunar rendering still needs an in-game smoke test.
