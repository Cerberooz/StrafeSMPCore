# Configuration upgrades

On startup and `/strafe reload`, bundled configuration files gain missing keys automatically.
Existing values remain authoritative, including false, zero, empty strings, nulls, lists,
and custom sections. Lists such as vote stages are preserved as a whole: new defaults do
not change existing rewards or append stages. A deliberately empty stage list remains empty.

Covered files: `config.yml`, `database.yml`, `messages.yml`, `blacklist_words.yml`,
`custom_items.yml`, `death_messages.yml`, `matches/tabs.yml`, `media/config.yml`,
`media/rewards.yml`, `Voting/voting_sites.yml`, and `Vote/streaks.yml`.
Module-specific reloads also upgrade their configuration before loading it.
The main reload updates database settings on disk; restart to change database connections.

Changed files receive an exact backup under `config-backups/<unique-id>/<file>`.
YAML comments are retained where supported by the parser; layout may be normalized when
new keys are added. Files needing no additions are not rewritten. Invalid YAML and duplicate
keys are rejected without replacing that file. Files are written via atomic replacement.
An upgrade can update earlier valid files before encountering an invalid file.

Legacy account settings in `config.yml` are copied into missing settings in `database.yml`
before bundled database defaults are added. Existing destination settings take precedence.
Legacy source settings remain present. Recovery journals, databases, templates and outboxes
are never configuration-upgrade targets.

To change an existing arena water limit to 40%, explicitly edit:

```yaml
battles:
  arena-cells:
    max-water-percent: 40.0
```

Reload and retry disabled cells through the arena GUI. Water sampling is approximate;
cells rejected early can report partial sample percentages. Water/lava near participant
spawn zones is independently rejected, even when total water is below the limit.
