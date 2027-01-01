# Voxy LOD Gen

> [!WARNING]
> **AI disclaimer:** The code of this mod was written by AI (Claude, by Anthropic). The author directs what it does
> and tests it in game, but does not review the code itself. It has been tested, but not on every setup or mod
> combination. Back up your worlds, and please report problems as an issue.
>
> This mod is mainly made for private use. You are welcome to try it, but it comes without any promise of support.

Generates distant terrain for [Voxy](https://modrinth.com/mod/voxy) LODs without creating or saving real chunks.
Minecraft 26.2, Fabric.

Instead of generating real chunks far away (slow, and they fill up the save), this mod runs the world generation
steps that shape what an LOD shows on its own thread pool, hands the result to Voxy and throws it away again.
Nothing is loaded, ticked or written to the region files.

What the LODs contain:

- **Terrain** of the dimension's generator, including worldgen mods (tested with Tectonic, Terralith, Biomes O'
  Plenty, Streams Reflowing, Incendium and Nullscape), in the Overworld, the Nether and the End. Superflat works
  too; a mod's own generator is tried, and given up for that dimension if it only fails outside the chunk system
- **Caves and ravines**, so their openings show from afar
- **Features** up to `featureRadius` chunks away: trees, plants, lakes...
- **Structures** within the same distance: villages, towers, ruins..., including those of structure mods; the terrain
  is flattened around them everywhere, like in the real world
- **Light** spread like vanilla's: shadows under trees and overhangs, dark caves, light around lava and glowstone

Trees that overlap differ in places from the real world: which one grows depends on the order chunks are
generated in, which is different every time even in vanilla. LODs with only terrain (beyond `featureRadius`) may
show the neighbouring biome's top block in a strip of a few blocks along biome borders, e.g. grass where the real
world has sand; this keeps their generation fast.

Chunks that already exist in the world (explored, with everyone's builds) are never generated: their LODs are read
straight from the save, without loading them, and sent again whenever they are saved with changes. Players see what
others explored and built far away, like with Voxy Server Side. Areas that only got terrain are sent again with
features once a player comes close enough.

Other players beyond the view distance are shown on the LODs too, like with Voxy Server Side: with their skin,
armor and what they hold, on what they ride (horses, boats...), lit as it is where they are, and with their name
tags, which stay readable from far away but are hidden behind terrain. Up close the game shows the real ones again.

With Voxy installed, `M` opens a 3D map: the camera rises high above you and shows the LODs from there, as far as
they reach. Drag to move, wheel to zoom, middle mouse button to turn, `C` to come back to you. Fog, clouds, rain and
the HUD are hidden while it is open, and the time of day can be chosen on it. In the Nether it looks straight down
and cuts the world open below the roof, at a height set with a slider (or Page Up/Down) to look through it layer by
layer. With a shader pack on, the map shows
the LODs alone in front of a plain background, as packs draw clouds and haze of their own. While the map is open, the
terrain around where it looks is generated first, also beyond `radius` (up to `mapRadius` from you): move it somewhere
unexplored and watch the land appear. Every player in the dimension shows on it with their face and name (others only
with `farPlayers` on). Both need the mod on the server, which then also limits them. A right click on the map opens a
menu for the spot it points at, with the height and biome of the ground there: set a waypoint (also one in
[Xaero's Minimap](https://modrinth.com/mod/xaeros-minimap), if installed), teleport there (where you may use `/tp`), copy
its coordinates or share them in the chat. `P` shows how far your LODs are, as a small view from above (north up): real chunks, with details, terrain
only and horizon, with you and where the map looks; a click on it moves the map there. `F2` on the map takes a
screenshot of the map alone, without its panels and markers. The waypoints are kept per world on this computer and show on the map with their name, and in the game with their
name and distance (off in the map's settings); a right click on one renames or deletes it. The structures in the LODs (villages, temples, strongholds...) show on
it too, each with an item that stands for it, and its name and place under the mouse; in survival and adventure mode they
stay hidden unless switched on in the map's settings, and the server can leave them out for everyone with
`mapStructures`. The map is adapted from
[3D Maps Voxy Addon](https://github.com/raben12paste/3D-maps-Voxy-Addon) (MIT licensed).

## Installing

- **Single player, and the host when playing with friends** (LAN, Essential...): install it next to Voxy. LODs are
  handed to Voxy directly.
- **Friends who join**: install it next to Voxy too, then they get LODs from the host over the network. Without it
  they simply get none.
- **Dedicated server**: install it on the server, and on every client that should get LODs.

The host and everyone who receives LODs need the same version.

## Settings

With [Mod Menu](https://modrinth.com/mod/modmenu) installed, the settings can be changed in game (Mods → Voxy LOD
Gen → settings); a world you host uses them as soon as you leave the screen. Otherwise edit `config/lodgen.json`,
created on first start:

| Option | Default | |
|---|---|---|
| `radius` | 256 | How far LODs reach, in chunks |
| `featureRadius` | 256 | Up to here LODs get features and structures; further away there is the horizon, or only terrain without it |
| `horizonRadius` | 512 | Up to here (in chunks), fast coarse LODs (Voxy levels L4 down to L1) fill the world straight from world noise, starting with a crisp L1 area around you (64 chunks) and the full L4 panorama before refining outwards, and are seamlessly replaced as real LODs arrive. Other players with this mod receive compact height/biome grids and their client writes the coarse LODs directly. Not under a ceiling (the Nether); in the End only the islands, the void stays empty; 0 turns it off. It was off by default up to 0.5.14 (26.2: 0.4.24); settings files from before `version` was added get it turned on once |
| `mapRadius` | 1024 | How far from you the 3D map may lead generation to where it looks, in chunks: that of the horizon, or of bare terrain if the horizon is off; 0 turns it off |
| `terrainFirst` | true | Only where the horizon does not reach (it has trees already): first bare terrain quickly up to the radius, then the details follow, closest first |
| `structures` | true | Structures in LODs |
| `sendSavedChunks` | true | Explored chunks become LODs too, read from the save, and are sent again when they change |
| `performance` | `BALANCED` | How much of the CPU generation may use: `VERY_LOW` (1 thread), `LOW` (an eighth of the cores), `BALANCED` (a quarter), `FAST` (half), `FULL` (all but two) or `CUSTOM`; while the single player game is paused at least `FAST` |
| `threads` | a quarter of the cores | Worker threads while playing, with `CUSTOM` |
| `threadsWhilePaused` | half of the cores | Worker threads while the single player game is paused, with `CUSTOM` |
| `tickTimeLimit` | 45 | While the server's ticks take longer than this many milliseconds on average, only one thread generates; 0 turns it off |
| `keepUnderground` | false | Also send what lies deep underground where no daylight reaches (only visible from inside caves) |
| `worldBorder` | true | No LODs beyond the world border, where nobody can go (also no horizon); when the border grows, the new land follows |
| `tileSize` | 16 | Chunks with features are generated in tiles of this size |
| `viewDistanceMargin` | 0 | Chunks this close beyond the view distance are left to the game |
| `sendToPlayers` | true | Send LODs to other players |
| `mapStructures` | true | Players with the 3D map open get where the structures in the LODs are (villages, temples, strongholds...), shown as markers |
| `farPlayers` | true | Show other players beyond the view distance on the LODs, with what they ride |
| `playerRadius` | -1 | `radius` for players without operator rights or the permission `lodgen.fullreach`; the host and operators get all of it. -1: the same for everyone, 0: no real LODs for them (only the horizon, if it is on) |
| `playerMapRadius` | -1 | `mapRadius` for players without operator rights or the permission `lodgen.fullreach`; -1: the same for everyone, 0: their 3D map leads generation nowhere |
| `maxChunksPerSecondPerPlayer` | 500 | Network limit per player (about 10 MB/s before the connection compresses it) |
| `maxHorizonChunksPerSecondPerPlayer` | 500 | Network limit per player for the horizon, a few dozen bytes per chunk. A low limit only slows down that player's horizon, not the LODs |
| `cacheSize` | 15360 | Dedicated servers only: generated LODs are kept in the world (`lodgen/cache`) up to this many MB for all dimensions together, so a player who comes later to where others were gets them without building them again (the regions used longest ago are deleted first; 0 turns it off). When mods add, remove or renumber blocks or biomes, older LODs in it are translated by name when read; it only starts again when `structures` or `keepUnderground` change |
| `checkForUpdates` | true | Ask GitHub at each start whether a newer version exists and say so in chat |
| `updateMessageDelay` | 10 | Seconds after joining a world before the update message shows |

## Commands

What is marked "operators only" can also be allowed or denied per player or group, see [Permissions](#permissions).

- `/lodgen` (or `/lodgen status`) shows the progress and speed, and roughly how long until terrain and details
  reach the radius (from how long chunks took lately; the 3D map and the horizon are not included)
- `/lodgen status all` (operators only) lists every player: whether they get LODs, how far, how far along they are,
  how much work they cause (chunks built for them and per second, their share, chunks they got) and their time left
- `/lodgen pause` / `/lodgen resume` pauses or resumes your own LODs (`/lodgen pause all` / `/lodgen resume all` for
  operators pauses or resumes for everyone; from the server console `/lodgen pause` does the same)
- `/lodgen performance [very_low|low|balanced|fast|full|custom <threads>]` (operators only) shows or changes the CPU
  preset on the fly and saves it to `config/lodgen.json`
- `/lodgen reset` sends your LODs of the current dimension again, e.g. after updating this mod. After deleting Voxy's data
  this happens by itself: the client keeps a marker from the server next to Voxy's data (`lodgen-marker`), and when it
  is gone on joining, the server sends all LODs again, in every dimension
- `/lodgen compare` compares the LODs around you with the real chunks there (for finding generation differences)
- `/lodgen pregen [radius]` (operators only) prepares what the server keeps for everyone around where it runs (the
  spawn from the console), up to `horizonRadius` or the given radius in chunks: the structures for the 3D map, then on a
  dedicated server real LODs into the cache (up to `radius` at most: with features up to `featureRadius`, terrain only
  beyond; it warns when they would not fit into `cacheSize`). Players get all of it at once when they come, also if
  nobody was online while it ran. The horizon needs no preparing; the folder `lodgen/samples` in worlds from older
  versions is not used anymore and can be deleted.
  Uses half the generation's threads and waits while it is paused or the server is slow; `/lodgen pregen stop` stops
  it, running it again goes on from there
- `/lodgen bench [radius]` (operators only) measures how fast this computer builds LODs with features around you, with
  the threads of the performance setting; the generation pauses meanwhile. Handy for choosing a performance level and
  for bug reports: the result is also saved to `lodgen/bench/` in the game (or server) folder, with the versions,
  hardware, settings and mod list, ready to attach to an issue. Clicking the file name in chat copies its path

The F3 screen shows a line with the speed, threads and performance level of the world you host, or how many LODs
came from the server. It can be switched off like every entry there (F3 + F6).

Progress is stored per player and dimension in `<world>/lodgen/players/`.

### Permissions

Without a permission mod, operators (permission level 2) may do everything and others only what concerns their own LODs.
A mod that works with Fabric's permission API, such as LuckPerms, can allow or deny each of these to players and groups;
where it says nothing, operator rights decide as before. The server console may always do all of it.

| Permission | Allows |
| --- | --- |
| `lodgen.status.all` | `/lodgen status all` |
| `lodgen.pause.all` | `/lodgen pause all` and `/lodgen resume all` |
| `lodgen.performance` | `/lodgen performance` |
| `lodgen.pregen` | `/lodgen pregen` |
| `lodgen.bench` | `/lodgen bench` |
| `lodgen.fullreach` | all of `radius` and `mapRadius` instead of `playerRadius` and `playerMapRadius` |

For example with LuckPerms: `/lp group vip permission set lodgen.fullreach true`

## Building

Voxy is not published to a maven repository and may not be redistributed, so the build compiles against a local
Voxy jar (`voxy_jar` in `gradle.properties`); it is not bundled.

`./gradlew runServer` starts a benchmark (`-Dlodgen.benchmark=true`): it generates around the world spawn without
a player or Voxy and logs the speed, discarding the results.
