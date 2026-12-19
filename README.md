# Syncer (Server Sync)

Server-driven synchronization of mods and configuration for Minecraft servers. Players keep only the Syncer jar installed; when they join a Syncer server from the multiplayer list, the mod checks the server's manifest, shows exactly what will change, downloads missing or updated mods/configs from the server, verifies their SHA-256 hashes, backs up replaced files, and asks for one Minecraft restart before joining.

## Requirements

- Minecraft **1.21.1**
- NeoForge **21.1.268+**
- Java **21**

Syncer must be installed on both the server and every client. Clients only need the Syncer jar; server mods and configuration are distributed automatically.

The server-side sync service is **dedicated-server only**. Integrated servers (singleplayer worlds and LAN worlds opened from them) do not start the sync HTTP endpoint, do not create `syncer/` server directories, and do not advertise Syncer; `/syncer` commands report that the service is not running there.

## Server setup

1. Install NeoForge 21.1.268+ on a dedicated server.
2. Put the Syncer jar and the mods you want the server to run in the server's `mods/` folder. Syncer never syncs itself: it recognizes its own jar primarily by the `syncer` mod id inside the jar, and only falls back to a tight filename check (`syncer.jar` or `syncer-<digits...>.jar`) when the jar's metadata cannot be read. Third-party jars such as `syncer-addon.jar` are not excluded when their mod id differs.
3. Start the server once. Syncer creates:
   - `config/syncer-common.toml` — common configuration:
     - `syncPort` (default `25566`) — TCP port for the HTTP sync endpoint.
     - `bindAddress` (default `0.0.0.0`) — address the HTTP sync server binds to. The default `0.0.0.0` listens on IPv4 only; for IPv6 (including link-local clients) set it to `::` or to a specific IPv6/link-local address (including the zone if required).
     - `publicSyncPort` (default `0`, meaning advertise `syncPort`) — port advertised to clients when the sync server is behind a port mapping/proxy.
     - `defaultModMode` (default `"sync"`) — default mode for mods not listed in `syncer/selection.json`; `"sync"` or `"server_only"`.
     - `adminPermissionLevel` (default `2`) — operator permission level required for Syncer administration.
   - `syncer/server-id.txt` — stable server identifier used for client state/backup directories.
   - `syncer/selection.json` — sparse per-mod mode overrides (`{"version": 1, "modes": {"some-mod.jar": "server_only"}}`).
   - `syncer/config/` — config overlay folder. Files placed here are mirrored into each client's `config/` folder (with backups of replaced files).
   - `syncer/client-mods/` — client-only mods folder. Jars here are **always** synced to clients and are never loaded on the server.

**Firewall / networking:** both the Minecraft game port and the Syncer sync port (`syncPort`, default `25566`) must be reachable by players. If you map the sync port through NAT or a proxy, set `publicSyncPort` to the externally reachable port. The sync endpoint uses plain HTTP (see Security).

If the sync HTTP port fails to bind or is otherwise blocked from starting (for example because it is already in use), no Syncer advertisement is sent and clients fall back to a normal Minecraft join, which may fail on a mod mismatch. If the port binds but is blocked by a firewall for remote clients, the client sync check fails and reports the connection error. Use `/syncer status` to check the HTTP state and any bind error.

### IPv6 link-local addresses and local testing

Server-list entries can use bracketed IPv6 literals. Link-local addresses (`fe80::...`) require a zone/scope ID in the multiplayer entry, using either the numeric interface index (`[fe80::...%4]:25565`) or the interface name (`[fe80::...%eth0]:25565`). The zone ID is the local interface on the player's machine (find it with `ip -6 addr` on Linux or `ipconfig` on Windows); an unbracketed `fe80::...` is only accepted without a port, and an IPv6 literal with both a zone and a `:port` must be bracketed as shown.

Syncer's manifest and file downloads use the same host as the multiplayer entry with the advertised sync HTTP port, for example `http://[fe80::...%254]:25566/syncer/v1/manifest` (the zone separator is RFC 6874 `%25` in URI form). The sync port must therefore also be reachable on that address, not only the Minecraft game port. Be sure the server's `bindAddress` listens on IPv6 (`::` or a specific IPv6/link-local address including the zone if required) — the default `0.0.0.0` listens on IPv4 only — allow `syncPort` (default `25566`) through the IPv6 firewall, and use the scoped address in the server list.

For same-machine dedicated-server testing, adding `localhost` or `127.0.0.1:25565` is the simplest option. Make sure the sync port (default `25566`) is reachable on `127.0.0.1` as well (or on the configured `bindAddress`).

## Admin usage

### In-game admin screen

1. Connect to the server as an operator (permission level at or above `adminPermissionLevel`, default 2).
2. Open **Mods** → select **Server Sync** → **Config**.
3. Syncer loads a snapshot with the revision, HTTP sync status/port, mod and config counts, warnings, all server mods, client-only mods, and the config overlay summary.
4. Each server mod has a toggle:
   - **Synced to both** — sent to clients and loaded on the server.
   - **Server only** — loaded on the server only.
5. Clicking the toggle saves immediately on the server. The button shows **Saving...** until the server acknowledges; on success the row updates and a saved message appears, on failure the previous mode is kept and the server's error is shown. Changes apply to the next player join/sync (no hot reload of already-connected clients).
6. Use **Refresh** to re-request the snapshot and **Done** (or Esc) to return to the Mods list.

If you are not connected to a server, or the server does not run Syncer/has no Syncer admin channel, the screen explains that clearly instead of failing. Non-operators receive an unauthorized message from the server.

### Console fallback commands

All `/syncer` commands require the configured permission level:

- `/syncer status` — prints service state, HTTP port, revision, mod/config counts, directories, and warnings.
- `/syncer reload` — reloads `syncer/selection.json` and rebuilds the manifest.
- `/syncer set <fileName> <sync|server_only>` — changes a server mod's mode and persists it immediately.

## Player flow

1. Install NeoForge 21.1.268+ and **only** the Syncer jar in `mods/`.
2. Add the server to the multiplayer list and select **Join**.
3. Syncer intercepts the join, checks the server manifest/advertisement, and shows the list of changes together with a warning that synced mod JARs are executable code. If there is nothing to change, joining continues automatically.
4. After confirmation, Syncer downloads files from the server's HTTP endpoint (not from Modrinth/CurseForge), verifies each file's SHA-256 hash, stages them, backs up replaced files, and replaces/adds/removes files while recording state.
5. Syncer prompts for a restart when files changed. Restart Minecraft once, then join normally.

Extra client-side mods that are not managed by the server are preserved unless they conflict by mod id. Previously installed stale files are removed only if they are unmodified; replaced/removed files are backed up first.

Client-side state and backups live in:

- `syncer/backups/<serverId>/<timestamp>/` — backups of files replaced or removed during a sync.
- `syncer/state/` — per-server installation state used to detect unmodified stale files and plan updates.

## Security model

- **Server-provided JAR files are executable code.** Syncer always shows the pending changes and requires explicit confirmation before downloading/applying them.
- Downloads come only from the server's advertised Syncer HTTP endpoint and are verified against SHA-256 hashes from the signed-by-possession / fetched manifest before anything is applied.
- Path traversal protections reject absolute paths, `..` segments, backslashes, drive letters, empty segments, and symlinks escaping the target root.
- The config overlay refuses to overwrite protected Syncer configuration files (`syncer-common.toml`, `syncer-client.toml`).
- Syncer itself is never synced or overwritten by a server.
- The sync endpoint uses plain HTTP without TLS; use it on a trusted network or tunnel it through a VPN.

## Limitations

- Sync is triggered from the multiplayer server-list **Join** button, not from Direct Connect or Quick Play. A newly typed Direct Connect address that has not been pinged/listed does not carry a Syncer advertisement and will not trigger pre-join sync; an already-listed/pinged server may still route through the intercepted join.
- A second reachable port is required for the sync HTTP endpoint (`syncPort`/`publicSyncPort`).
- There is no hot reload of mods/configs; mod and config changes take effect on the next restart/join.
- The admin UI requires being connected to the server as an operator; offline/local editing of the UI is not supported (use `syncer/selection.json` and `/syncer reload` on the server).
- Syncer self-update is manual: replace the Syncer jar on server and clients yourself.
- `syncer/client-mods/` entries are always synced and have no per-mod toggle.
- LAN discovery is not supported; integrated/LAN servers do not run the Syncer server sync service.

## Build and development

Requires Java 21 and Gradle 9.9.4 (no Gradle wrapper is committed):

```bash
gradle clean test build
```

Run the dedicated server smoke test with Gradle's `runServer` configuration (clean the `run/` directory first). Tests use JUnit 5.
