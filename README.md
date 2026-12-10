# MkMaint

> **Vibe warning:** This plugin was vibe-coded. I have not reviewed the code and take no responsibility for any bugs, data loss, or issues caused by running it. Use at your own risk.

PaperMC 26.3 plugin for planned server restarts, in two kinds:

- **Forced** — runs at the given time no matter who is online. The last 15 minutes are announced in chat (15, 10, 5, 3, 2, 1 min, then 30, 10, 5…1 s).
- **Soft** — needs no time. Runs within the soft restart window (default 02:00–06:00) once the server has been empty there for 15 minutes; a join resets the wait.

Both end with `/restart` (Paper uses `restart-script` from `spigot.yml`).

## Commands & Permissions

- `/mkmaint` (`/mkmaint help`) — show interactive plugin help.
- `/mkmaint force <czas> [powód]` — plan a forced restart at a date (`24.12 04:00`), a clock time (`04:00`, next occurrence) or after a delay (`30m`, `2h`, `1h30m`).
- `/mkmaint soft [powód]` — plan a soft restart.
- `/mkmaint cancel` — cancel planned restarts.
- `/mkmaint status` — show planned restarts.
The optional reason is shown in chat announcements, `/mkmaint status` and the MkBridge embed. With `dChat` installed, announcements go through it, so MkBridge also posts them to the Discord chat.

- `mkmaint.admin` (`op`) — use all of the above.

Plans are kept in memory only, so they are lost when the server stops.

## MkBridge

MkMaint registers a `java.util.function.Supplier` service returning a map with `state` (`scheduled`, `countdown`, `soft`, `restarting`), `time` (`Instant`, forced restart time or countdown end) `window` (soft restart hours) and `reason`. MkBridge shows it in the Discord status embed.

## Configuration

- `plugins/MkMaint/config.yml` — soft restart window (`soft-restart.window-start` / `window-end`, `HH:mm`, may wrap past midnight).
- `plugins/MkMaint/messages.yml` — MiniMessage translations (Polish by default).

## Build & Dev Server

Requires Java 25.

```bash
make build   # builds build/libs/MkMaint-1.0.0.jar
make server  # sets up and starts a local Paper 26.3 dev server
```

## License

[GNU GPL v3.0](LICENSE)
