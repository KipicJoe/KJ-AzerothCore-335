# KJ Azeroth 335 — Putting a WoW Server Inside an Android Phone

> A person who cannot write code, using AI (DSHBox), turned a 3.3.5a server into a phone app in two evenings of spare time.
> Tap "Start Server" on the phone: sandbox → database → auth server → world server come up one by one. Point a PC client at the phone's IP and you are in the game.

<p align="center">
  <img src="images/01-app-home.jpg" width="300" alt="Home">
  <img src="images/15-game-enter-world.jpg" width="600" alt="In game">
</p>

**Version 11.3.9** · Source and docs only — **no APK, no client, no game data**

[中文说明](README.md) · [Dev log](docs/开发日志.md) · [Build guide](docs/构建说明.md) · [FAQ](docs/常见问题.md)

---

## What this thing actually does

- **Phone = server**: the APK ships a proot sandbox with a slim arm64 Debian rootfs, and runs `mariadbd`, `authserver` and `worldserver` inside it.
- **PC = client**: on the same LAN, set `realmlist.wtf` to the phone's IP, then log in, create a character and play.
- **The app = remote control**: home screen shows four status lamps (sandbox / database / auth / world); the database page creates accounts and runs connection diagnostics; the core page picks CPU cores; the bot page sets Playerbot count; the GM page sends GM commands; the item page searches and edits item stats; the script page drops `.lua` files and hot-reloads them.

The `192.192.192.15` you see in the screenshots is that phone's LAN IP.

## Screenshots — the app (6)

<p align="center">
  <img src="images/01-app-home.jpg" width="300" alt="Home">
  <img src="images/02-app-database.jpg" width="300" alt="Database">
</p>
<p align="center">
  <img src="images/03-app-cpu.jpg" width="300" alt="CPU">
  <img src="images/04-app-bots.jpg" width="300" alt="Bots">
</p>
<p align="center">
  <img src="images/05-app-gm.jpg" width="300" alt="GM">
  <img src="images/06-app-lua.jpg" width="300" alt="Lua">
</p>

## Screenshots — actually playing (10, phone as server + laptop as client)

<p align="center">
  <img src="images/10-game-login.jpg" width="620" alt="Login">
  <img src="images/11-game-login2.jpg" width="620" alt="Login">
</p>
<p align="center">
  <img src="images/12-game-create-dk.jpg" width="410" alt="Death knight">
  <img src="images/13-game-create-mage.jpg" width="410" alt="Mage">
  <img src="images/14-game-create-troll.jpg" width="410" alt="Troll hunter">
</p>
<p align="center">
  <img src="images/15-game-enter-world.jpg" width="620" alt="Enter world">
  <img src="images/16-game-attack.jpg" width="620" alt="Attack">
</p>
<p align="center">
  <img src="images/17-game-combat.jpg" width="620" alt="Combat">
  <img src="images/18-game-spell.jpg" width="620" alt="Spell">
</p>
<p align="center">
  <img src="images/19-game-fight.jpg" width="620" alt="Fight">
</p>

## How a non-programmer built this

I did not know what `git` was when I started. The loop was:

1. Describe what I want in plain language: lamps must map one-to-one, the button must actually start things, GM commands must work, item stats must be editable.
2. All the Java / HTML / SQL / shell was written by **AI inside DSHBox**. My job: install the APK, tap, screenshot, and paste the exact error text back.
3. Exact error text matters. "Extraction failed" alone told us nothing; the log revealed `env.zip` was double-compressed inside the APK. Another time everything failed with `cat: not found` — the sandbox simply has no `cat` binary.
4. Nine versions later (11.3 → 11.3.9), it works.

Treat this repo as a sample of **how far a beginner + AI can go**: you do not need to read the code, but you do need the "describe → get evidence → let AI fix" loop.

## Huge thanks to the AzerothCore developers

**Without [AzerothCore](https://github.com/azerothcore/azerothcore-wotlk) this project would not exist for a second.**

- AzerothCore — the entire 3.3.5a core: `worldserver`, `authserver`, SRP6 login, the SOAP console, the database schema, the Eluna script API. Years of work by many people. All I did was move it into a phone-shaped box, and AI did the moving.
- What impressed me most is not the code volume but the **discipline**: consistent layout, config naming, SQL organisation, module interfaces, coding style. Because it is disciplined, AI can read it and change it correctly — and a person who cannot code can dare to touch it.
- [mod-playerbots](https://github.com/mod-playerbots/mod-playerbots) — bots that keep a private server populated (the "24 players" in the screenshots).
- [mod-eluna](https://github.com/azerothcore/mod-eluna) — the Lua engine behind the script page.
- Also MariaDB, proot, Debian, OpenSSL maintainers, and every stranger who answered a question on the AzerothCore Discord.

**If this repo makes you want to play 3.3.5a, go star AzerothCore. That is the real engineering.**

## What is in here

```
src/            Android-side Java (UI, proot launcher, service manager, database, extractors, importer)
assets/         WebView UI (index.html + app.js) and server config templates (etc/, lua_scripts/)
res/            Title-bar layout and icons
build.sh        Six-step build (aapt2 → javac → d8 → assemble → zipalign → apksigner)
docs/           Dev log per version, build guide, FAQ, credits
images/         Screenshots (6 app + 10 gameplay)
```

**Deliberately excluded**: built APKs, `env.zip` (59MB rootfs), `db.zip` (168MB database snapshot), `data.zip` (1.2GB map data), `keystore.jks` (signing key), and any credentials.

## Real bugs I hit and fixed

| Symptom | Actual cause | Fix |
|---|---|---|
| "Extraction failed" forever | `env.zip` was deflated inside the APK; streaming 59MB failed on device | Store it uncompressed; read via `openFd().createInputStream()` |
| Sandbox down but reported as "database failed" | Return value of `sandboxCheck()` was discarded | Sandbox became step 0; four lamps map one-to-one |
| No yellow "starting" state | Native status only had 0/2, JS collapsed `sbx===1` to 2 | Three states in both layers |
| Lamps stuck yellow after stop | `ServerStopper` never reset the other three states | Reset in `finally`; state derives from live processes |
| World server crashed after 35s | OpenSSL 3 ships without RC4 → `ARC4.cpp:27` assertion | Point `OPENSSL_CONF`/`OPENSSL_MODULES` at in-sandbox paths, load legacy provider |
| "Cannot connect to database" while auth was alive | `DbHelper` only used the unix socket and silenced stderr | TCP first, socket fallback, keep error text |
| Every SQL failed with `cat: not found` | rootfs has no `cat`; old code used it to read result files | Read `rootfs/tmp` files directly from Java |
| Chinese item names not found | Names live in `item_template_locale` where `locale='zhCN'` | Join zhCN, fuzzy match name/cname/entry |
| `SyntaxError` when clicking an item | Spell fields appended after the JSON object closed | Close array → append fields → close object |
| GM 401 / `Command can not be empty` | Missing SOAP account; prefixed `<ns1:command>` argument | Auto-create `acore` with GM=3; send unqualified `<command>` |

More detail in [docs/开发日志.md](docs/开发日志.md) (Chinese).

## Running it yourself

This repo contains **only the app source**. The server binaries and data are yours to prepare (too large, and licensed separately):

1. Build a rootfs that can run `mariadbd` / `authserver` / `worldserver` (slim arm64 Debian), pack it as `assets/env.zip`.
2. Prepare a 3.3.5a database snapshot and map data (`db`, `data`).
3. Run `build.sh` per [docs/构建说明.md](docs/构建说明.md), install the APK.
4. Start it, watch the four lamps, point `realmlist.wtf` at the phone IP.

No Android SDK required — the script uses the aapt2 / d8 / apksigner jars under qemu.

## Legal

- No World of Warcraft client files, game assets, map data or database contents are included. Those belong to Blizzard Entertainment.
- [AzerothCore](https://github.com/azerothcore/azerothcore-wotlk) is licensed **AGPL-3.0**; this repo only holds the launcher/UI glue (MIT) and does not include its source.
- Please keep this to your own devices at home. Do not run a paid server with it.

---

<p align="center">
  Dedicated to every <a href="https://github.com/azerothcore/azerothcore-wotlk">AzerothCore</a> developer — your disciplined code let someone who cannot code build on top of it.
</p>
