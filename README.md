# MkMaint

> **Vibe warning:** This plugin was vibe-coded. I have not reviewed the code and take no responsibility for any bugs, data loss, or issues caused by running it. Use at your own risk.

PaperMC 26.3 plugin for scheduled server restarts. Once the planned time has passed and the server is empty, a 15-minute countdown is announced in chat (15, 10, 5, 3, 2, 1 min, then 30, 10, 5…1 s) and `/restart` runs at the end (Paper uses `restart-script` from `spigot.yml`). If a player joins during the countdown, it stops and starts again once the server is empty.

## Commands & Permissions

- `/mkmaint` (`/mkmaint help`) — show interactive plugin help.
- `/mkmaint restart <czas>` — plan a restart at a clock time (`04:00`, next occurrence) or after a delay (`30m`, `2h`, `1h30m`).
- `/mkmaint cancel` — cancel the planned restart.
- `/mkmaint status` — show when the restart will happen.
- `mkmaint.admin` (`op`) — use all of the above.

The plan is kept in memory only, so it is lost when the server stops.

## MkBridge

MkMaint registers a `java.util.function.Supplier` service returning a map with `state` (`scheduled`, `waiting`, `countdown`, `restarting`) and `time` (`Instant`). MkBridge shows it in the Discord status embed.

## Configuration

- `plugins/MkMaint/messages.yml` — MiniMessage translations (Polish by default).

## Build & Dev Server

Requires Java 25.

```bash
make build   # builds build/libs/MkMaint-1.0.0.jar
make server  # sets up and starts a local Paper 26.3 dev server
```

## License

[GNU GPL v3.0](LICENSE)
