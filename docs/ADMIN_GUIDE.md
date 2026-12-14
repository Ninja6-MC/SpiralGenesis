# SpiralGenesis — Admin & Architecture Guide

This is the reference for server owners who want to know exactly how SpiralGenesis picks a
spot, what it stores, and how to size a world for it. For installation and day-to-day use,
start with the [README](../README.md). Installing onto a server people already play on has
its own section, [section 10](#10-installing-on-an-existing-server).

**Contents**

1. [How allocation works](#1-how-allocation-works)
2. [The spiral, precisely](#2-the-spiral-precisely)
3. [Terrain rules](#3-terrain-rules)
4. [Placement strategies](#4-placement-strategies)
5. [Join and respawn lifecycle](#5-join-and-respawn-lifecycle)
6. [Spawn protection](#6-spawn-protection)
7. [Stored data](#7-stored-data)
8. [Tuning with `/sgen simulate`](#8-tuning-with-sgen-simulate)
9. [Sizing and world generation](#9-sizing-and-world-generation)
10. [Installing on an existing server](#10-installing-on-an-existing-server)
11. [Uninstalling](#11-uninstalling)
12. [Testing checklist](#12-testing-checklist)
13. [Where the code lives](#13-where-the-code-lives)

---

## 1. How allocation works

A player joins for the first time. SpiralGenesis:

1. Reserves the next **spiral index** - a global counter, shared across all players, that
   maps to a grid cell. The reservation is atomic, so two players joining at the same
   moment can never land in the same cell. The counter is SpiralGenesis' own, stored in
   `data.yml` (section 7); reserving an index is not a land claim.
2. Loads that cell's chunks asynchronously and probes **candidate points inside the cell**,
   spiralling outward from its centre.
3. Accepts the first (or best, depending on strategy) candidate that passes every terrain
   rule in §3 and, where GriefPrevention is installed, is clear of existing claims
   (section 6).
4. If every candidate in the cell fails, reserves another index and starts again - up to
   `safety.max-scan-attempts` cells. A cell whose every candidate is inside an existing
   claim is skipped and does not count toward that limit.
5. If all attempts are exhausted, settles on the best candidate seen anywhere during the
   scan rather than dropping the player at world spawn. Only a candidate a player can
   survive on qualifies: one that fails no rule but low ground, an ocean biome, a pit or
   rough terrain, and passes the respawn re-check in section 5. A point on water, lava or
   powder snow, without headroom, beside lava or powder snow, or with lava or water above
   the feet in the box around it is never the fallback.
6. If no candidate qualifies, nothing is recorded. The player is held at a standing point
   at world spawn, the console says so, and their next join allocates again, past the
   cells this scan spent.

Two nested searches, in other words: an outer one over cells, an inner one within a cell.
The inner search is what keeps one bad block from throwing away an entire 500×500 plot.

Probes are spread one per tick, and chunks load through Paper's async API, so allocation
never blocks the main thread. Worst case is `max-scan-attempts × max-candidates` probes —
96 at the defaults, and far fewer in practice. That bounds the number of ticks the search
occupies, not the wall-clock time: each probe waits on its chunk first, and on ungenerated
terrain that wait dominates. Pregenerating is what turns the bound into a fast join.

---

## 2. The spiral, precisely

Given an origin `(X₀, Z₀)` and a cell size `N`, the world coordinates at the centre of grid
cell `(u, v)` are:

```
X = X₀ + u · N
Z = Z₀ + v · N
```

Indices walk clockwise with segment lengths growing every two turns
(1, 1, 2, 2, 3, 3, 4, 4, …), moving East → South → West → North:

```
                             (-1,-1) ───> (0,-1) ───> (1,-1) ───> (2,-1)
                                ▲                                    │
                                │    (0,0) [P1] ───> (1,0) [P2]      │
                                │                      │             ▼
                             (-1,0)                    ▼           (2,0)
                                ▲                   (1,1) [P3]       │
                                │                      │             ▼
                             (-1,1) <──── (0,1) <──────┘           (2,1)
                              [P5]         [P4]                      │
                                                                     ▼
```

| Index | Cell (u, v) | Direction | World offset from origin (N = 500) |
| :--- | :--- | :--- | :--- |
| 0 | (0, 0) | origin | (0, 0) |
| 1 | (1, 0) | East | (+500, 0) |
| 2 | (1, 1) | South | (+500, +500) |
| 3 | (0, 1) | West | (0, +500) |
| 4 | (-1, 1) | West | (-500, +500) |
| 5 | (-1, 0) | North | (-500, 0) |
| 6 | (-1, -1) | North | (-500, -500) |
| 7 | (0, -1) | East | (0, -500) |
| 8 | (1, -1) | East | (+500, -500) |
| 9 | (2, -1) | East | (+1000, -500) |
| 10 | (2, 0) | South | (+1000, 0) |

Indices are consumed, not recycled. A cell that fails every candidate burns its index
permanently — which is why the in-cell search matters on ocean-heavy worlds.

---

## 3. Terrain rules

Each candidate point is checked against the surface height plus eight terrain samples
spread across the candidate's own chunk. The surface is the ground: the top of the
`MOTION_BLOCKING_NO_LEAVES` heightmap, followed down past natural plants (bamboo, sugar
cane, cactus, natural logs, leaves, grass and flowers) to the first block that is not one.
A spawn is therefore never placed on top of a bamboo stalk or a bare log, and a spawn
structure is built at ground level and replaces the plants in its footprint. A candidate
whose feet or head would be inside a trunk or stalk fails `NO_HEADROOM` and the search moves
on. A candidate is rejected for any of these reasons, which are the same names
`/sgen simulate` reports:

| Reason | Rule | Config |
| :--- | :--- | :--- |
| `LOW_SURFACE` | Surface sits below the minimum height. | `safety.min-surface-y` (63) |
| `OCEAN` | Surface biome is any ocean variant. | — |
| `HAZARD` | Block underfoot is water, lava, ice, packed/blue ice, seagrass, kelp or powder snow. | — |
| `NO_HEADROOM` | Not enough clear space for a player to stand. | — |
| `NO_FLOOR` | Nothing under the point that the respawn re-check in section 5 counts as a floor, so the plot would fail that re-check at once. | — |
| `PIT` | Sits more than the allowed depth below the median of surrounding terrain — ravines, canyons, sinkholes, craters. | `safety.max-pit-depth` (8) |
| `ROUGH` | Surroundings vary more sharply than allowed — cliff edges, spikes, jagged ground. | `safety.max-roughness` (12) |
| `NEARBY_HAZARD` | Lava or powder snow within the sampled surroundings. | — |
| `NEARBY_FLUID` | Lava anywhere in the box around the point, or water above the feet in it: 9 by 9 blocks centred on the point, from one below the feet to three above. | - |
| `CLAIMED` | The square around it would overlap an existing claim. Only where GriefPrevention is installed; see [existing claims](#existing-claims-and-allocation). | `protection.size` (9) |

Two details worth knowing:

**Why `PIT` and `ROUGH` exist.** The heightmap reports a ravine floor as "the surface",
because nothing is above it. Without a shape check, a player drops 40 blocks into a canyon
and the plugin considers that a success. Comparing the candidate against the terrain around
it is what catches those cases.

**Water nearby is fine, up to the feet.** Water or ice a few blocks away, level with the
ground or the feet, is a lake shore or river bank: a good spawn, not a bad one. Water
higher than the feet in the box around the point flows down onto it or stands over it, and
fails `NEARBY_FLUID`.

Terrain samples are taken from fixed positions inside the candidate's own chunk rather than
in a ring around the point. A ring would cross into neighbouring chunks whenever a candidate
sits near a chunk edge, which is common; reading those would force chunk generation, and
skipping them would quietly disable the checks.

The samples are eight columns, so a lava pool between them is not seen. `NEARBY_FLUID` reads
every block of the box around the point instead: 405 blocks, once per candidate. Lava
spreads 3 blocks from its source in the overworld, so a source at the edge of the box
reaches the block beside the point. A point within 4 blocks of a chunk edge has a box that
reaches into the neighbouring chunks, up to three of them, and those are loaded before the
candidate is scored. They are next to where the player is sent, so they load for the
player's view on arrival anyway. On Folia, a column in a neighbouring chunk that belongs to
another region is skipped rather than read.

---

## 4. Placement strategies

`placement.strategy` decides which candidate inside a cell wins:

| Strategy | Behaviour | Cost |
| :--- | :--- | :--- |
| `FIRST_SAFE` *(default)* | Take the cell centre if it passes, otherwise the first viable point spiralling outward. Stops as soon as it finds one. | Often a single candidate: its chunk and up to three neighbours. |
| `FLATTEST` | Probe every candidate, take the one with the least height variation. | Always spends the full `max-candidates` budget. |
| `HIGHEST` | Probe every candidate, take the highest at or below `placement.height-ceiling`. | Always spends the full `max-candidates` budget. |

`height-ceiling` (default 110) keeps `HIGHEST` from stranding players on jagged mountain
peaks while still preferring hills over lowlands.

`placement.stride` (default 16) is the distance between candidates; 16 is one chunk and the
minimum, since anything smaller puts multiple candidates in the same chunk.
`placement.max-candidates` (default 12) is reduced automatically if `cell-size` and `stride`
cannot fit that many without the search leaving the cell.

---

## 5. Join and respawn lifecycle

### Bedrock (Geyser + Floodgate)

1. Bedrock client connects through Geyser; Floodgate authenticates the Xbox Live gamertag
   automatically (UUIDs of the form `00000000-0000-0000-0009-…`).
2. `PlayerJoinEvent` fires. If the UUID is absent from `data.yml`, allocation runs and the
   player is teleported to the result.

### Java (`allocation.trigger: FIRST_ACTION`, the default)

1. Java client connects. `PlayerJoinEvent` fires and the player is **held**, not allocated.
2. If a login plugin is installed it holds the player in limbo, suppressing their movement
   and interactions. SpiralGenesis observes only actions that arrive intact, so it waits.
3. The player authenticates. Their actions stop being suppressed.
4. Their first uncancelled movement, interaction or item drop allocates the plot, saves the
   coordinates, and teleports them.
5. Returning players have their respawn point restored.

Where no login plugin is installed, nothing cancels anything and step 4 happens on the
player's first step, effectively immediately.

This is deliberately **not** tied to a particular login plugin. There is no shared
authentication API in this ecosystem, but every login plugin enforces limbo by suppressing
what an unauthenticated player does. Gating on that covers AuthMe, nLogin, LibreLogin,
OpeNLogin and anything else, including plugins that do not exist yet.

Suppression takes more than one form and the gate reads all of them. This was verified by
reading how each plugin actually implements limbo, not assumed:

| Plugin | Movement | Interaction / drops |
| :--- | :--- | :--- |
| AuthMe 5.6.0 | `setTo(from)` at `HIGHEST`, never cancelled | cancelled at `LOWEST` |
| OpeNLogin | `setTo(from)` at `HIGH`, descent permitted | cancelled at `LOWEST` / `HIGH` |
| LibreLogin (Paper) | cancelled at `LOWEST` | cancelled at `LOWEST` |

Two of the three never cancel a move at all; they rewrite its destination instead, which
avoids the "too many packets" disconnect that repeated teleporting causes. An event pinned
that way arrives uncancelled, so the gate checks that a move actually changed the block the
player occupies rather than trusting that it was delivered. Descending movement never counts,
because OpeNLogin declines to pin a falling player at all and applies no block-column test
when doing so, so a held player drifting sideways as they fall would otherwise open the
gate. Once free, walking produces level moves continuously, so this costs nothing.

### When the gate cannot read your login plugin

If players are never placed, or are only placed once `action-timeout-seconds` fires, the
gate cannot see your login plugin's limbo. A plugin that suppresses actions below the Bukkit
event layer produces nothing for the gate to observe.

Every login plugin can run console commands on a successful login. Point one at
SpiralGenesis and the guesswork disappears:

```
# AuthMe: plugins/AuthMe/commands.yml
onLogin:
  placePlayer:
    command: 'sgen allocate %p'
    executor: CONSOLE
```

`/sgen allocate <player>` places a player who has no plot yet and does nothing for anyone
who already has one, so it is safe to run on every login. It is not `/sgen reassign`, which
discards an existing plot and consumes a fresh spiral index.

Consult your own plugin's documentation for the equivalent section; the placeholder for the
player's name differs between them.

### Limitations

Three limitations follow, all minor. Clicking air cannot open the gate, because Bukkit
reports every air interaction as cancelled regardless of who is listening; a block
interaction works. If AuthMe is configured with `AllowUnauthedMovement` enabled, an
unauthenticated player really can walk, so movement stops being proof and the gate may open
early. And `nLogin` and `JPremium` are closed source, so their limbo implementations have
not been verified the way the three above were; if you run either, watch the startup log and
confirm players are not placed before they log in.

If AuthMe specifically is installed, its `RegisterEvent` / `LoginEvent` allocates the player
the instant they authenticate rather than on their next action. This is a convenience, not a
requirement: allocation is idempotent, so whichever path fires first wins, and if the AuthMe
API cannot be bound the action gate still covers it. A warning is logged in that case.

`allocation.action-timeout-seconds` (default 300) is the backstop. A player connected that
long without producing a single uncancelled action is allocated anyway, with a warning. This
prevents a login plugin whose limbo cannot be read from leaving players permanently
unallocated. Set it to `0` to wait indefinitely instead.

### Java (`allocation.trigger: ON_JOIN`)

Allocation runs on `PlayerJoinEvent`, exactly as it does for Bedrock.

Correct on an online-mode server, and on a network that authenticates at the proxy or on a
separate backend server, because a player reaching this server is already authenticated.
**Do not use it on a server running a login plugin locally**: it allocates before the player
has proven anything, which permanently burns a spiral index per connection and races the
login plugin's own position restore. SpiralGenesis logs a warning at startup if it sees a
known login plugin while this trigger is set.

### Starter kits on first allocation

Use console commands on first allocation to give a kit even when a player's login
account was registered on another server with a shared account database:

```yaml
allocation:
  first-allocation-commands:
    - 'kit starter {player}'
```

The list is empty by default. `{player}` expands to the player name and `{uuid}` to
their UUID. `/sgen reload` picks up changes. Commands run on the player's thread
once their first plot teleport completes, including a successful retry of a failed
teleport. Commands still owed are saved in the player record and survive quits and
restarts; a later completed arrival runs them, including placement on rejoin. Ordinary
returning players, `/sgen reassign`, admin spawn moves and in-cell repairs do not run them. Players who predate installation do not receive a kit this way.

Remove the kit command from the login plugin's register hook so new registrations
do not receive two kits. For AuthMe, remove it from `onRegister` in `commands.yml`.
With `allocation.action-timeout-seconds` enabled, allocation can happen before a
player authenticates; the kit commands then run while they are still in login limbo.
Set the timeout to `0` to wait indefinitely for an uncancelled action instead.

A run-once marker is saved in the player's `data.yml` record before dispatch. A
crash after that write may skip part or all of the kit; it is never retried. A warning
names unfinished batches once on the next load, then clears and saves the diagnostic
flag. The run-once marker stays set. Check the named player's inventory and any kit
plugin delivery logs to confirm what arrived, then run the configured kit command
from the console by hand for anything missing. Do not remove the run-once marker.
Failed commands also produce warnings.

### Players from before the plugin was installed

On every path above, a player without a record who played on the server before
SpiralGenesis was installed is left alone: no plot is allocated, no index is reserved, their
bed or respawn anchor is kept, and they are not moved or gated. The console says so once per
player per run, at info. `/sgen reassign <player>` gives such a player a plot when you want
them to have one; `/sgen allocate` refuses them and says the same. Reassigning replaces
their respawn point with the new plot, including a bed or respawn anchor they had set, and
`/sgen setspawn` does the same; section 10 covers installing onto a live server.

"Before" is the server's first-played time for the player against `installed-at` in
`data.yml` (see section 7), not merely whether they have joined before: a player who first
joined after the install and left before being placed is still allocated on their next
visit. A player whose server data file carries no first-played time at all was written by
a server that never ran Bukkit, and counts as before. A player who already has a record is
never skipped, so one owed a placement is still placed.

### Respawn

The plugin sets the player's respawn location at allocation time and handles
`PlayerRespawnEvent` at `HIGHEST` priority. The genesis plot is the fallback, replacing
world spawn, and three things always outrank it:

* a working bed or respawn anchor;
* a respawn point forced elsewhere, such as by `/spawnpoint`;
* a respawn location another plugin sets, such as EssentialsX respawn-at-home or
  spawn-on-death, or Multiverse.

The handler acts only on a respawn already headed for the plot, or one whose respawn point
failed - a broken bed, an emptied anchor - and fell back to world spawn. Everything else is
left where it was going.

The plot is re-checked on the way through, because it was validated once - when it was
allocated - and cells are 500 blocks wide. Spawn protection claims only a
`protection.size` square around the spawn point, and only when `protection.enabled` is
true (it is off by default) and GriefPrevention is present, so never on Folia (see
section 6). Anyone can flood a spawn, pour lava on it, or dig the ground out from under
it, and without a re-check the owner respawns into it, dies, and respawns into it again.

The check starts **on death**, not on respawn. That buys the seconds a player spends on the
death screen, so a plot that can be repaired in time is usually already fixed before they
click respawn, and it is the only half that works on Folia (see below). It loads the plot's
chunk, re-checks whether the player still fits, whether the ground is still there, and
whether anything lethal is at their feet, head or underfoot, and repairs the plot if not.

`PlayerRespawnEvent` then acts as the backstop for a repair that has not finished yet. That
event is synchronous and cannot wait for a chunk, so it judges only what is already
resident:

* **Plot chunk loaded and still safe.** Respawn at the plot, as before. Costs nothing extra.
* **Plot chunk loaded and unsafe.** Respawn at world spawn as a holding position, with the
  repair already running.
* **Plot chunk not loaded.** Respawn at the plot as before. Sending every unverifiable
  respawn to world spawn would penalise the ordinary case - a plot nobody is standing on -
  to catch the rare one.

> **Folia.** Folia's respawn computes the position itself and never fires
> `PlayerRespawnEvent`; the method that does fire it throws `UnsupportedOperationException`
> there. On Folia the whole of the above rests on the death-time repair, which updates the
> player's respawn point before the respawn reads it. Both platforms are covered by a CI
> entry that kills a real client in-world and asserts where it comes back.

**Repair never moves a player out of their own cell.** It re-searches the cell they already
hold, using the same terrain rules and the same `placement.max-candidates` budget as
allocation, and their spiral index does not advance. That is deliberate: relocating them
would make griefing somebody's spawn a way to evict them from their land. On success the new
point is written to `data.yml` under the same index, their respawn point is updated, and they
are teleported to it - logged at `INFO`.

The cell is the one the plot was allocated in: its index on its own spiral centre, at the
origin and cell size recorded for that centre in `data.yml`. `/sgen setcenter`, or a reload
with a new `origin` or `cell-size`, does not change which ground a repair searches. A point
set with `/sgen setspawn` is on no spiral, so there is no cell to search: when it fails its
re-check the player is sent to world spawn with a warning, the point is left as it is, and it
is up to an operator to set a new one.

The point that failed its re-check is never the replacement, even when it still scores as
acceptable; the repair moves on to the next candidate. If every other sampled candidate in
the cell fails, the warning says that no safe point other than the one that failed was
found, the player is sent to world spawn, and **their plot assignment is left unchanged**.
`max-candidates` defaults to 12 of the 961 points that fit a 500-block cell, so "no
candidate passed" is not evidence the plot is unusable, and discarding the assignment over
it would lose their land for good. Raise `placement.max-candidates` if you see this warning
repeatedly.

### Re-checking a new plot on arrival

Allocation judges a plot from blocks read the moment its chunk loads. Lava or water that
flows onto it a few ticks later was not there to see, and without another look the first
anyone hears of it is the player dying there. So a new plot is re-checked once, 5 seconds
after the player first reaches it: after a first allocation, a placement recorded while
they were away, a re-asserted teleport, or `/sgen reassign`.

The re-check is the one the death path runs: whether anything lethal is at the feet, head
or underfoot and whether the ground is still there, read on the thread that owns the plot's
chunk. When it fails and the player is still at the point, within 3 blocks of it, the
in-cell repair moves them as it would after a death, and logs the same lines. A player who
has died or walked away by then, or whose plot has changed since, is left alone; the death
re-check still covers their plot.

That is the only one. Nothing watches plots after it, and arrival grants no invulnerability
or fire resistance, which would hide a bad spawn rather than avoid it.

### Re-asserting a teleport that never happened

Allocation records the plot and then teleports the player to it. A login plugin holding an
unauthenticated player can refuse that teleport - LibreLogin cancels every
`PlayerTeleportEvent` while its limbo has them - which used to leave `data.yml` claiming a
location the player had never been to, with nothing to reconcile it.

The teleport is now retried once, on that player's next uncancelled action: the same signal
the allocation gate uses, and by then whatever was refusing teleports has let go. Both the
original failure and the retry are logged.

This is session-scoped. A player who disconnects before producing any action is not retried
on their next login, because nothing recorded distinguishes them from a player who reached
their plot and walked away. `/sgen tp` and `/sgen setspawn` remain the manual remedies.

### Visiting a plot with `/sgen tp`

`/sgen tp <player>` re-checks the plot before it sends you, using the same live-block check
the respawn path uses, and then **teleports you either way**. A plot that fails the check
gets you a warning first:

```
That plot is no longer safe to stand on. Going anyway - watch yourself.
```

It warns rather than refuses because seeing the damage is the reason to run it. This is the
command the section above and the refused-teleport warning both name as the manual remedy,
so a version that declined to go where it was pointed would be useless for the case it
exists to serve. It does not relocate you either: you asked for one specific point, not a
safe point near it.

The check loads the plot's chunk, so there is a short pause before you move; the plot is
almost never resident when you run this, since nobody is standing on it. If the check itself
fails - the chunk cannot be loaded, say - you are told so, sent anyway, and the cause is
logged.

The teleport itself can still be refused, by the same kind of plugin the section above
describes. `/sgen tp` reports that rather than claiming to have moved you, so running it as
the manual remedy tells you whether the remedy worked.

Nothing here repairs the plot. `/sgen tp` is for looking; `/sgen setspawn` and
`/sgen reassign` are for fixing.

---

## 6. Spawn protection

SpiralGenesis can claim a small square of ground around each player's spawn point, so
their bed, their first chest and the block they land on are covered the moment they
arrive. It is **off by default**, it needs
[GriefPrevention](https://github.com/TechFortress/GriefPrevention) installed, and turning
it on or off changes nothing about allocation: a player gets the same plot, the same index
and the same teleport whether the claim succeeds, fails or is never attempted. Allocation
does keep new spawns off claims that already exist, but it does so whenever
GriefPrevention is installed, protection on or off; see
[existing claims and allocation](#existing-claims-and-allocation).

SpiralGenesis needs no claim plugin, and a server without one is fully supported. The
three setups, and what each one does with claims:

| Setup | Spawn claims created | Allocation avoids existing claims |
| :--- | :--- | :--- |
| No GriefPrevention, or Folia | No | No: terrain only |
| GriefPrevention, `protection.enabled: false` (the default) | No | Yes, whoever owns them |
| GriefPrevention, `protection.enabled: true` | Yes | Yes, whoever owns them |

[Existing claims and allocation](#existing-claims-and-allocation) covers the second and
third rows, and [without GriefPrevention](#without-griefprevention-and-on-folia) the
first. Apart from those two subsections, most of the rest of this section concerns only
the last row, and so do `/sgen protect`, `/sgen release-all` and the `release` argument on
`/sgen reassign`: without spawn protection active they have nothing to act on.

The claim is deliberately much smaller than the plot. See
[the claim is small on purpose](#the-claim-is-small-on-purpose) below, which is the part
players ask about.

### The `protection:` block

```yaml
protection:
  enabled: false
  provider: GRIEF_PREVENTION
  size: 9
  claim-as: ADMIN_CLAIM
```

| Key | Default | What it does |
| :--- | :--- | :--- |
| `enabled` | `false` | Whether any claim is created at all. Off is genuinely off for claiming: nothing is claimed and the provider is never asked. Allocation still avoids existing GriefPrevention claims wherever GriefPrevention is installed; see [existing claims](#existing-claims-and-allocation). |
| `provider` | `GRIEF_PREVENTION` | Which plugin creates the claim. `GRIEF_PREVENTION` is the only implementation shipped. `NONE` claims nothing, the same as `enabled: false`. An unrecognised name falls back to `NONE`, not to the default, and is logged at warning. |
| `size` | `9` | The side of the claimed square in blocks, centred on the spawn point. `9` means four blocks out in every direction from the block the player lands on. Clamped to 3-255. Also the square allocation keeps clear of existing claims, with `enabled` on or off. |
| `claim-as` | `ADMIN_CLAIM` | Whether the claim is an administrative claim the player is trusted onto, or an ordinary claim the player owns and pays for. An unrecognised name falls back to `ADMIN_CLAIM`, logged at warning. |

All four are re-read by `/sgen reload`, which rebuilds the provider from scratch, so a
changed `size` or `claim-as` takes effect without a restart.

**`size` is always odd.** An even square has no centre block, so "the player stands in the
middle of their claim" cannot be honoured at that size without biasing the square a block
to one side. An even value is rounded **up** to the next odd number - `8` becomes `9` -
and the correction is logged at warning on every config load, naming both the configured
value and the value actually used:

```
protection.size is 8, which is even and so has no centre block for the spawn point
to sit on. Using 9 instead. Set an odd size to silence this.
```

The file still reads `8` afterwards, which is exactly why that warning repeats on every
load rather than being said once. A value outside 3-255 is clamped, and warned about the
same way. The clamp runs first and both ends of the range are odd, so a value that had to
be clamped never needs rounding as well: you get one line, not two.

### What the startup log tells you

One line at enable says which provider was chosen. If you read nothing else in this
section, read that line on your own server.

| Situation | Level | Line |
| :--- | :--- | :--- |
| Working | INFO | `Spawn protection: GriefPrevention, 9x9 ADMIN_CLAIM around each player's spawn.` |
| `enabled: false` | none | Silence is deliberate. This is the default install, and it has to read exactly as it did before the feature existed. |
| `provider: NONE` | INFO | `Spawn protection is enabled but its provider is NONE, so nothing will be claimed.` |
| GriefPrevention not installed | INFO | `Spawn protection is configured for GriefPrevention, which is not installed on this server. Nothing will be claimed.` |
| Folia | INFO | `Spawn protection is configured for GriefPrevention, which does not run on Folia. Nothing will be claimed, and everything else behaves exactly as it does without this feature.` |
| GriefPrevention present, its own startup failed | WARNING | `GriefPrevention is enabled but has not published its API, so no spawn claims will be created. This usually means its own startup failed - check the log above for its errors.` |
| `size` below GriefPrevention's minimum | WARNING | Names both numbers; see [the minimum claim size](#the-minimum-claim-size-the-one-that-catches-people) below. The "working" line above is then deliberately not printed. |
| GriefPrevention installed, any `enabled` | INFO | `Allocation avoids existing GriefPrevention claims: a spawn whose protection.size square would overlap one is not chosen.` Printed each time allocation binds to its world, separately from the lines above; see [existing claims](#existing-claims-and-allocation). |

There is no per-player line for any of these. Every condition above is a server-wide
setting that would otherwise produce one identical line per joining player, which is how a
log gets trained out of being read.

### Without GriefPrevention, and on Folia

**Not installed.** Nothing is claimed and nothing else changes. The provider resolves as
absent at startup, every claim request answers "no provider" and stays silent, and
allocation, reassign, setspawn and revalidation all behave exactly as they do with
`enabled: false`. There are no claims for allocation to avoid either, so it checks terrain
only. You can leave `protection.enabled: true` in the file on a server with no claim
plugin; it costs one INFO line at boot and nothing else.

**Folia.** GriefPrevention does not run on Folia at all - it declares no `folia-supported`
flag, so Folia refuses to load it, and no configuration on either side will make it
appear. SpiralGenesis detects the platform, picks the no-op provider, and says so once at
INFO rather than leaving a silence that reads like a bug. Allocation does no claim check
there either, and never tries to load GriefPrevention's classes to find out. Nothing about
`folia-supported: true` in SpiralGenesis' own `plugin.yml` becomes dishonest by this: the
plugin still runs on Folia in full, and the one feature that cannot work there says so
instead of failing quietly.

**GriefPrevention installed but broken.** If GriefPrevention is enabled and has not
published its API - usually because its own startup failed, and its errors will be above
yours in the log - SpiralGenesis warns and falls back to claiming nothing. That case gets
its own line because a plugin visibly present, with protection visibly on, and no claims
appearing, is the hardest state in this feature to work out from the outside.

### `ADMIN_CLAIM` and `PLAYER_CLAIM`

This is the setting to decide before you turn the feature on, because the two values
behave differently in ways their names do not suggest.

| | `ADMIN_CLAIM` (default) | `PLAYER_CLAIM` |
| :--- | :--- | :--- |
| What GriefPrevention creates | An administrative claim, owned by the server, with the player granted `Build` and `Manage` trust on it | An ordinary claim the player owns outright |
| Claim blocks | None. Charged to nobody | The full area, charged to the player's balance |
| Works with a zero starting balance | Yes | No: every claim is refused until players are given blocks |
| `MinimumWidth` / `MinimumArea` | Exempt. GriefPrevention applies neither to admin claims | Enforced |
| `MaximumNumberOfClaimsPerPlayer` | Does not count against it | Counts against it |
| Player can share it with `/trust` | Yes | Yes |
| Player can resize, subdivide or abandon it | No | Yes |

`ADMIN_CLAIM` is the default because it is the one that works on an untouched
GriefPrevention install, and on a server that starts players at zero claim blocks. Its
cost is ownership: the player is trusted to build there and to hand out trust there, which
is what makes the claim useful to them, but the claim itself is not theirs.

The trust half is worth spelling out, because it is the half GriefPrevention does not
derive for you. `Build` and `Manage` are separate grants in its permission model -
`Manage` is not implied by `Build`, and `Build` is not implied by `Manage` - so the claim
carries both. `Build` is the ground, the bed and the first chest; `Manage` is what
`/trust`, `/containertrust`, `/accesstrust` and `/untrust <player>` check for, so the
player can invite a friend onto their spawn plot and withdraw the invitation again
without an administrator.

What stays with the server is `Edit`: resizing, subdividing and deleting. GriefPrevention
will not let that level be delegated on an administrative claim at all - it belongs to
`griefprevention.adminclaims` - so on an `ADMIN_CLAIM` server those three are an operator's
job. So are three trust commands that GriefPrevention checks against `Edit` as well as
`Manage`: `/permissiontrust`, `/untrust all`, and `/untrust` aimed at a player who is
themselves a manager on the claim. The player can hand out trust but cannot make anyone
else a manager, and cannot clear the claim's trust list in one go. If that is the wrong
trade for your server, `PLAYER_CLAIM` is the alternative, and the two sections above are
its price.

**How a player can lock themselves out of their own plot.** GriefPrevention holds one of
`Build`, container or access trust per player per claim, and a new grant of one of those
replaces the old one instead of adding to it. `Manage` is kept in a separate list and is
not affected. A player who runs `/accesstrust` or `/containertrust` on their own name -
almost always by mistake - replaces their `Build` with the lower level. Their `Manage`
survives and does not help: GriefPrevention only lets someone grant a level they hold
themselves, so they cannot give `Build` back. A second manager an operator has added can
replace the plot holder's `Build` with any level that manager holds themselves; one added
with `/permissiontrust` alone holds none of the three and cannot downgrade anyone. Nobody
without `Edit` can remove the plot holder's `Manage`, because `/untrust` on a manager is
one of the three `Edit` commands above.

Nothing repairs this on its own. An administrative claim has no owner to fall back on,
and SpiralGenesis recognises its own claims by the owner's `Build` grant, so once that is
gone `/sgen protect` no longer treats the claim as one of its own and will not touch it.
An operator puts it right by standing in the claim and running `/trust <player>`, after
which SpiralGenesis recognises the claim again.

`PLAYER_CLAIM` gives the player a claim that is genuinely theirs, and every one of
GriefPrevention's rules then applies to it. Read the next two sections before switching.

### The minimum claim size, the one that catches people

GriefPrevention refuses a player-owned claim smaller than either of two settings in
`plugins/GriefPrevention/config.yml`:

| Setting | Stock default |
| :--- | :--- |
| `GriefPrevention.Claims.MinimumWidth` | `5` |
| `GriefPrevention.Claims.MinimumArea` | `100` |

**A 9x9 square is 81 blocks, and 81 is below 100.** So on a stock GriefPrevention install,
`claim-as: PLAYER_CLAIM` with the default `size: 9` claims nothing, for every player, for
ever, until one of those two numbers changes. It is not an edge case and it is not
something you did wrong: it is what the two sets of defaults do when you put them
together.

That is why the default is `ADMIN_CLAIM`, which GriefPrevention exempts from both
settings.

SpiralGenesis checks this once at startup and warns naming both numbers, so the log says
which number to change instead of reporting an anonymous failure:

```
Spawn protection is configured for a 9x9 claim, which GriefPrevention will not accept
from a player on this server: GriefPrevention's MinimumArea is 100 and a 9x9 square is
81 blocks. No spawn claim will be created until protection.size is raised,
GriefPrevention's minimum is lowered, or protection.claim-as is set to ADMIN_CLAIM,
which the minimum does not apply to.
```

Your three options, if you want `PLAYER_CLAIM`:

* Raise `protection.size` to `11`. An 11x11 square is 121 blocks, which clears the stock
  `MinimumArea` of 100. **Read the next section before picking this one**: 121 is also
  more than the claim blocks a stock GriefPrevention gives a new player.
* Lower `GriefPrevention.Claims.MinimumArea` to 81 or less. That affects every claim on
  your server, not only spawn claims.
* Leave `claim-as: ADMIN_CLAIM`.

### Claim blocks

Under `PLAYER_CLAIM` the claim is paid for out of the player's claim-block balance, one
block of balance per block of area. The two GriefPrevention settings that decide whether a
new player can afford it are:

| Setting | Stock default | What it is |
| :--- | :--- | :--- |
| `GriefPrevention.Claims.InitialBlocks` | `100` | The balance a player starts with |
| `GriefPrevention.Claims.Claim Blocks Accrued Per Hour.Default` | `100` | What they earn per hour played |

A stock install therefore hands a brand new player 100 blocks. A 9x9 claim needs 81, which
they can afford - and it is refused anyway, by the minimum area above. An 11x11 claim
clears the minimum area at 121 blocks and is then **more than the 100 they start with**,
so it is refused for the other reason. Getting `PLAYER_CLAIM` working on an otherwise
stock GriefPrevention means changing at least one number on GriefPrevention's side
whichever route you take. On a server that starts players at zero, which is a common
hardening, `PLAYER_CLAIM` protects nobody at all.

A refusal for claim blocks is not permanent and not a fault: players accrue blocks for
time played, so the same square can succeed later. Nothing retries it on its own - run
`/sgen protect` when you want it retried. SpiralGenesis checks the balance itself before
asking GriefPrevention, because GriefPrevention's own API would take the player negative
rather than refuse, and the refusal names both numbers:

```
the player holds 40 claim blocks and the claim needs 81. Give new players a starting
balance, shrink protection.size, or set protection.claim-as to ADMIN_CLAIM, which costs
them nothing.
```

`GriefPrevention.Claims.MaximumNumberOfClaimsPerPlayer` is honoured under `PLAYER_CLAIM`
too. It is `0` - unlimited - on a stock install; if you have capped it, a player already
at the cap is refused rather than quietly handed one more claim than you allowed. Admin
claims count against nobody's cap.

### Existing claims and allocation

Wherever GriefPrevention is installed, allocation keeps new spawns off ground that is
already claimed, **whether or not `protection.enabled` is on**: players claim their bases
either way. Every claim counts, whoever owns it - a player's own claim, an administrative
claim, and a spawn claim SpiralGenesis made earlier and left behind, for example by
`/sgen reassign` without `release`.

* **What is tested.** A candidate is rejected, as `CLAIMED`, when the `protection.size`
  square centred on it would overlap an existing claim. That is the square a spawn claim
  there would cover, and the same square is used with protection off: it keeps the same
  distance from a neighbour's claim either way, and a server that turns protection on
  later, or runs `/sgen protect`, finds the square around each new spawn free to claim
  rather than refused. A larger `size` keeps new players further from existing claims, at
  the cost of more rejected candidates.
* **A claimed candidate costs no chunk.** The test reads GriefPrevention's own claim index
  and needs no terrain, so it runs before the candidate's chunk is loaded, as the world
  border test does. Its cost is one lookup per chunk the square touches - at most 4 at the
  default `size: 9` - and a comparison per claim listed in those chunks. It does not grow
  with the number of claims on the server.
* **A wholly claimed cell is skipped.** When every candidate in a cell is inside a claim,
  the scan moves on to the next cell and logs `Skipped plot #0,3: every candidate spawn is
  inside an existing claim.` Like a cell skipped for overlapping another centre's plot
  (section 7), it uses up its index but does not count toward `safety.max-scan-attempts`,
  so a claimed town around the origin cannot spend the scan's budget and be reported as
  the spiral outgrowing the world border. A cell where only some candidates are claimed
  counts as usual, and a claimed candidate is never the least-bad fallback. If one claim
  covers everything inside the world border, the scan walks past it until its cells are
  outside the border and reports that.
* **Other unusable cells are logged too.** When player allocation finds no usable candidate
  and moves on, it logs an INFO line such as `Skipped plot #0,3: no usable candidate spawn.
  Rejections: {OCEAN=12}.` Counts belong to that cell, not the whole scan; a candidate can
  fail more than one rule. These cells still count toward `safety.max-scan-attempts` as
  before. Simulation and in-cell repair scans do not print this line.
* **Unclaimed builds are not detected.** Nothing looks at the blocks players have placed,
  which would be costly on a live server and unreliable. Keep the origin away from them;
  see section 10.
* **Only with GriefPrevention.** Without it there is no claim check. On Folia, where
  GriefPrevention cannot run, there is none either.
* **Repairs check only other people's claims.** A revalidation repair searches the
  player's own cell, where the claim nearest its candidates is usually their own spawn
  claim, so it rejects a candidate as `CLAIMED` only when its `protection.size` square
  reaches into a claim that is not theirs. A claim counts as theirs when they own it or
  are trusted on it by name at any level (`/accesstrust`, `/containertrust`, `/trust` or
  `/permissiontrust`); trust given to `public` does not count. Administrative claims
  follow the same rule, which is what keeps an `ADMIN_CLAIM` spawn claim, trusting its
  player with Build and Manage, usable. Inside a subdivision the subdivision decides, as
  GriefPrevention does: its own trust, or its parent's unless it inherits nothing. When no
  candidate is left, the repair fails as any other failed repair does.
* **`setspawn` does not check.** `/sgen setspawn` puts the spawn exactly where the
  operator says.

A claim made after the scan chose a plot, but before the player was placed, can still be
in the way. The next section covers that.

### Overlapping claims

GriefPrevention refuses any new claim that overlaps an existing one, and SpiralGenesis
treats that as an ordinary outcome rather than an error. The player keeps their spawn and
loses the protection, nothing is retried, nothing is moved, and the existing claim is
never touched.

On the two paths that allocate - first allocation and `/sgen reassign` - allocation has
already avoided every claim it could see, so an overlap there means a claim was made in
the moment between choosing the plot and placing the player, who now stands inside it
without build rights. That is logged at `WARNING`, naming the claim and its owner:

```
No spawn claim for 06e7b6b2-9f1c (first allocation): the square overlaps
claim 214 (Steve). The claim appeared after allocation chose this plot, so
the player is placed inside it without a claim of their own. Move them with
/sgen reassign if the claim is not theirs.
```

On `/sgen setspawn` and a revalidation repair the overlap is logged at `INFO`, because
there it is usually the player's own claim:

```
No spawn claim for 06e7b6b2-9f1c (sgen setspawn): the square overlaps
claim 214 (Steve). They keep the spawn, and their cover there is whatever
that claim already gives them.
```

That last clause is careful on purpose. Moving a spawn a few blocks, as either path can,
lands the new centre inside the player's *own* spawn square, and the overlap reported is
then their existing claim - they are exactly as covered as they were a moment ago. But
`setspawn` can also put a spawn inside somebody else's claim, where the player has no
protection at all. Read the claim number and the owner before deciding which one you are
looking at.

It is not one line per joining player, whatever it might look like. A claim is only ever
asked for when a spawn point is created or moved - first allocation, `/sgen reassign`,
`/sgen setspawn`, and a revalidation repair - so the most this can produce is one line per
player per spawn placement, which is the same ceiling as the line reporting a claim that
succeeded. `/sgen protect` does not come through here at all; it reports counts.

A square refused for being smaller than GriefPrevention's minimum is the exception and
stays at `FINE`, where you will not see it. That one is not per-player: it is your
`protection.size` against a number in GriefPrevention's config, it is true for everybody
until one of the two is changed, and the startup report two sections above already names
both numbers. Repeating it per player would say nothing the console had not already said.

That matters most in one direction, and it is the reverse of what people expect.

**Under the default `ADMIN_CLAIM`, a player cannot later claim the ground around their own
spawn themselves.** The admin claim is sitting there, GriefPrevention refuses an
overlapping claim, and a player can neither resize nor abandon an administrative claim to
make room. They can claim the rest of their plot right up against the square, but not
through it, and their own claim and the spawn square stay two separate things. If you want
players to be able to grow their spawn claim outward with a golden shovel in the ordinary
way, that is what `PLAYER_CLAIM` is for - and the two sections above are its price.

An overlap the other way round is ordinary on a server that has been running a while:
turning protection on for the first time, or running `/sgen protect`, will meet ground
people have already claimed for themselves. Those are reported as already claimed, counted
as skipped, and left alone.

### The claim is small on purpose

The claimed square is a few blocks across. The plot is `cell-size` blocks across, 500 by
default. **The rest of the plot is not claimed, and is not meant to be.**

That is the design rather than a limitation to work around. The spawn square exists so
that a player who has just arrived, owns nothing, and does not yet know the server's claim
commands cannot lose their bed and their first chest to the first person who walks past.
Claiming the whole 500x500 plot for them would hand every player who ever joins a claim
larger than most servers give anyone, would cost 250,000 claim blocks a head under
`PLAYER_CLAIM`, and would make the spiral's clean non-overlapping cells useless to anybody
who wanted to build together.

**Players are expected to claim the rest themselves, in the normal way** - a golden
shovel, or `/claim`, or whatever your server has taught them. Say so wherever you tell new
players what to do, because nothing in the game will tell them. The spiral layout is what
makes it easy: their cell is theirs alone, nobody else is ever allocated inside it, and
there is nothing to negotiate around except their own spawn square.

Raising `protection.size` well above the default is possible - the range runs to 255 - but
every block of it comes out of the ground the player would otherwise claim for themselves,
and under `PLAYER_CLAIM` out of their balance. A 255x255 claim is 65,025 blocks.

### When a spawn moves

Several paths create or move a spawn point, and each of them claims the new square. Two
rules hold across all of them:

* **A claim can never cost a player their plot.** The claim is asked for after the spawn
  is final and written to storage, and a provider that refuses, or breaks outright, still
  leaves the player allocated, teleported and with their respawn point set.
* **Nothing is deleted unless you ask in as many words.** Exactly two things in the
  whole plugin remove a claim: the `release` argument on `reassign` here, and
  `/sgen release-all confirm` for uninstalling (section 11).

| Path | The new spawn | The old claim |
| :--- | :--- | :--- |
| First allocation | Claimed last of all - after the spawn is stored, the respawn point set and the teleport requested | There is none |
| `/sgen reassign <player>` | Claimed | Left standing, with its coordinates and world named in the command output. See the note below on removing it |
| `/sgen reassign <player> release` | Claimed | Released, if it is still recognisably the claim SpiralGenesis made. The only path that moves a spawn and deletes a claim |
| `/sgen setspawn <player> [x y z]` | Claimed | Left standing and reported in the command output. There is no `release` argument here |
| Respawn revalidation repair | Claimed at the repaired point | Left standing and reported to the server log, since this path has no command output |
| Teleport re-assert | Nothing at all. The stored spawn has not moved, so the claim already there is the right one | Unchanged |

**Removing a claim a reassignment has already left behind.** Use GriefPrevention's own
commands at the coordinates in the message, which is what the message tells you to do and
the same answer `setspawn` gives below. Re-running `reassign` will not do it: `release`
acts on the spawn the player is leaving *at the moment the command runs*, and `reassign`
always moves them, so a second run would send them on to a third plot and release the
claim around the second one - leaving the square you were told about exactly where it was.
The advice would have cost you a second reassignment and deleted the one claim you had not
asked about. The message says so. Decide before you run the command, not after, and the
`release` argument does the whole job.

`setspawn` has no `release` argument for a grammatical reason rather than a different
answer to the same question: the command already ends in an optional `[x y z]`, so a
trailing word after it could not be told apart from a coordinate. Remove the old claim
with GriefPrevention's own commands if you want it gone; the line SpiralGenesis prints
tells you exactly where to stand.

A mistyped third argument on `reassign` is refused, not ignored.
`/sgen reassign Steve relase` does nothing at all rather than reassigning without
releasing, because the one word whose job is to authorise a deletion must never be
guessed at.

**What `release` will and will not delete.** It removes a claim only when everything still
matches what SpiralGenesis would have created at that point: the same square to the block,
no subdivisions inside it, and either the same owner under `PLAYER_CLAIM` or - under
`ADMIN_CLAIM`, where there is no owner to compare against - an administrative claim
carrying the explicit `Build` trust SpiralGenesis grants in the same breath as creating
one. `Build` and not `Manage` is deliberately the signature it looks for: claims created
before SpiralGenesis granted `Manage` carry only `Build`, and they are still ours. A
claim the player has since resized outward over their house, one belonging to somebody
else, or one made by hand is reported and left completely alone. Declining costs you one
stale square; deleting the wrong claim costs a player everything inside it.

Both `reassign` and `setspawn` act on an online player, as they always have, so neither is
a way to tidy up after somebody who has left.

### Backfilling players who predate the feature

Allocation runs once per player, for a player who has no plot yet. So turning protection
on protects the next person to join and nobody who was already there - everyone already in
`data.yml` has a spawn and no claim, and nothing in the ordinary run of the plugin will
ever revisit them.

```
/sgen protect
```

takes no arguments, is gated on the existing `spiralgenesis.admin` permission, and adds no
new permission node. It walks every stored spawn and claims the square around it.

* **It is safe to run twice.** A square that is already claimed answers "already claimed"
  and is counted as skipped. There is no flag in `data.yml`, nothing to migrate, and no
  way for an interrupted run to leave anything in a state a later run reads wrongly. Run
  it again after fixing a setting that was refusing claims.
* **Under `ADMIN_CLAIM` it also repairs an existing spawn claim that is missing the
  `Manage` grant.** SpiralGenesis granted `Build` alone before this was fixed, which left
  those players unable to `/trust` anyone onto their own plot. A claim that is still
  recognisably one of ours - the same square, no subdivisions, the owner trusted on it -
  has the missing grant added, and the fact is said in the skip reason. The claim is
  otherwise untouched, it is still counted as skipped rather than created, and a claim that
  is not recognisably ours or already carries both grants is not written to at all.
* **It does not freeze the server.** The work has to happen on the main thread, and a
  large `data.yml` has thousands of entries, so the job does a bounded slice per tick - at
  most 50 entries, and at most two milliseconds - and carries on across ticks until it is
  done. You get an acknowledgement immediately and the report when it finishes.
* **It is far more expensive under `PLAYER_CLAIM`.** Reading an offline owner's
  claim-block balance makes GriefPrevention load that player's data from its own storage,
  synchronously. A backfill's owners are offline almost by definition, so several hundred
  entries is several hundred file or database reads. The default `ADMIN_CLAIM` never reads
  a balance at all. The wall-clock half of the bound above exists for exactly this, and it
  is why the command takes noticeably longer on a `PLAYER_CLAIM` server.
* **It refuses to start when protection is not active**, naming `protection.enabled` and
  `protection.provider` rather than reporting a failure, and it refuses to start a second
  run while one is in flight.
* **Spawns whose world is not loaded are skipped, not failed.** A multi-world server that
  has retired a world still has those players in `data.yml`, and there is nothing to claim
  around a point that does not currently exist.

The report is counts out of a total, plus the reason the first failure failed, because a
count of failures with no cause is a count nobody can act on:

```
Spawn protection backfill finished: 128 created, 12 skipped, 0 failed, out of 140
stored spawns.
```

It also goes to the server log, so a backfill started from the console and one started in
game leave the same record.

### Claim geometry, for the curious

The square is `size` blocks on a side, centred on the spawn block. Vertically it follows
GriefPrevention's own `/claim` command exactly: it starts one block below
`GriefPrevention.Claims.ExtendIntoGroundDistance` beneath the spawn block - five by
default, so six blocks down - and reaches the world's build height. Matching the command
matters, because a claim made any other way behaves differently the first time somebody
tries to resize it with a shovel.

A world where GriefPrevention has claiming switched off - its
`GriefPrevention.Claims.Worlds` setting - gets no claims, and that is reported once per
world rather than once per player. Nothing in SpiralGenesis can override it; it is
GriefPrevention's own per-world setting.

---

## 7. Stored data

`plugins/SpiralGenesis/config.yml` holds settings you edit. `plugins/SpiralGenesis/data.yml`
holds runtime state you generally should not — including `current-spiral-index`, the live
spiral position.

```yaml
# data.yml
current-spiral-index: 12
installed-at: "2026-08-17T01:58:12.402Z"
active-centre: 0
centres:
  '0':
    x: 0
    z: 0
    cell-size: 500
    next-index: 12

players:
  # Bedrock player (Floodgate)
  00000000-0000-0000-0009-01f4c3a2b100:
    name: "*BedrockWarrior"
    client: "BEDROCK"
    centre: 0
    assigned-index: 0
    grid-u: 0
    grid-v: 0
    x: 0.5
    y: 72.0
    z: 0.5
    world: "world"
    assigned-date: "2026-08-17T02:00:00Z"

  # Java player (AuthMe)
  a1b2c3d4-e5f6-7890-abcd-ef1234567890:
    name: "JavaCrafter"
    client: "JAVA"
    centre: 0
    assigned-index: 1
    grid-u: 1
    grid-v: 0
    x: 500.5
    y: 68.0
    z: 0.5
    world: "world"
    assigned-date: "2026-08-17T02:05:00Z"
```

A record can also carry `placement-owed: true`. It is written when a player disconnects
while their plot is being found: the plot is recorded against them, and the key says they
have not been placed on it yet. They are placed when a new player would be allocated:
under the default `FIRST_ACTION`, on their first uncancelled action after they next join,
and at once on joining under `ON_JOIN` and for Bedrock players. The key is then removed.
It is absent from every other record, and a record without it is not owed anything.

A top-level `structures` table records the structure placed on each plot, when spawn plot
structures are on; see [Spawn plot structures](#spawn-plot-structures).

`centres` records every spiral the server has allocated on. Moving `origin.x` or
`origin.z` (including with `/sgen setcenter`) or changing `cell-size` does not move the
plots already handed out, so it starts a new centre with the next free id and its own
counter, and each record's `centre` names the spiral its `assigned-index` is on. Plots are
named `#centre,index` in commands and logs, for example `#1,4`; a point set with
`/sgen setspawn` is `#-1`. Going back to a geometry used before resumes that centre where
it left off. Before a new cell is used it is tested against every recorded plot of another
centre, by that plot's whole cell, and against every point set by hand, by its column; a
cell that overlaps one is skipped, logged as `Skipped plot #1,9: its cell overlaps plot
#0,7 of <player>.`, and does not count toward `max-scan-attempts`. `current-spiral-index`
is the counter of `active-centre`, the centre allocated on last. A file written before
centres were recorded has no `centres` and no `centre` keys: its records are all on centre
0, which is recorded at the `origin` and `cell-size` configured when the file is first
loaded.

`installed-at` is when the plugin first recorded anything on this server, and is what
decides which players are left alone as having played before it was installed (section 5).
It is written once, on the first start that finds it missing, and kept from then on. A fresh
install takes the current time. A file written by an earlier version takes the earliest
`assigned-date` it holds, since that version allocated the first player to join on their
first action; with no assignment in it, the current time. Every write of a record (a
repair, `/sgen reassign`, `/sgen setspawn`) rewrites its `assigned-date`, so the earliest
one can be later than the real install, which leans toward leaving players alone. It is an
ISO-8601 instant, quoted or not, and can be edited, for example moved back to allocate
players who joined in between.

Writes are coalesced and flushed off the main thread. To reset a single player, use
`/sgen reassign <player>` rather than editing the file by hand.

### Format stability and rollback

The `data.yml` format is frozen as of 1.0.0-beta.1: later releases read what this one
writes, and a change to it is a breaking change that needs a major version. Upgrading from
1.0.0-alpha.1 or 1.0.0-alpha.2 is in place and needs no migration step. An upgrade from
1.0.0-alpha.1 also takes the 1.0.0-alpha.2 changes: an `origin.world` that names no loaded
world stops allocation until corrected, and the owner of a spawn claim created under
`ADMIN_CLAIM` cannot `/trust` anyone on it until `/sgen protect` repairs it (see
`CHANGELOG.md`, 1.0.0-alpha.2). Before upgrading, stop the server and copy
`plugins/SpiralGenesis` somewhere safe. To roll back, stop the server, restore that copy
and start the older jar. Do not put a `data.yml` written by a newer version under an
older jar; that is not supported.

1.0.0-beta.2 upgrades 1.0.0-beta.1 in place and is the one exception so far: its only
addition, the top-level `structures` table, is ignored by 1.0.0-beta.1 and kept when that
version saves (see [What `data.yml` records](#what-datayml-records)), so its `data.yml`
can go back under the 1.0.0-beta.1 jar. Take the same copy first all the same. Its first
start, and every `/sgen reload`, creates `plugins/SpiralGenesis/structures/` with the
three default templates even with structures off, never overwriting a copy already there;
the folder left behind after a rollback does no harm. A structure is placed only when a
plot is first allocated, so a plot allocated under 1.0.0-beta.1 after a rollback gets none
automatically once 1.0.0-beta.2 is back; `/sgen structure <player> place` places it.

1.0.0-beta.3 leaves the `data.yml` format as 1.0.0-beta.2 wrote it, so its `data.yml` can
go back under the 1.0.0-beta.2 jar. Take the same copy first all the same. A player held
at world spawn because no safe plot was found has nothing recorded, so they are allocated
again on their next join under either jar.

1.0.0-beta.4 adds three optional keys to a player record, `first-allocation-commands-owed`,
`-run` and `-incomplete`, written only while `allocation.first-allocation-commands` is
non-empty (see [Starter kits on first allocation](#starter-kits-on-first-allocation)). Its
`data.yml` can go back under the 1.0.0-beta.3 jar: that version ignores the keys and
keeps them when it saves, so a later move forward to 1.0.0-beta.4 does not run a kit
twice, and a player still owed one is given it on their next completed arrival. Take the
same copy first all the same. A player allocated while 1.0.0-beta.3 runs is never owed a
kit, so give it by hand; 1.0.0-beta.3 also leaves the owed marker in place if you
reassign that player, so the kit then runs at the new plot.

1.0.0 leaves the `data.yml` format as 1.0.0-beta.4 wrote it, so its `data.yml` can go back
under the 1.0.0-beta.4 jar unchanged. Take the same copy first all the same.

### When `data.yml` cannot be read

A missing file, or one that is empty, is a fresh install: the spiral starts at index 0.
A file that exists and does not parse is never treated that way, because starting from
index 0 would hand every returning player a new plot, in cells other players already own.
Instead the plugin stays enabled and storage is marked failed:

* One SEVERE line reports the parse error, and the file is copied aside as
  `data.yml.broken-<timestamp>` (UTC, for example `data.yml.broken-20260922T051132Z`)
  before anything else can touch it.
* Nothing is saved. Not the periodic flush, not `/sgen reload`, not shutdown, so the file
  on disk stays exactly as it was.
* Nobody is allocated and no respawn point is changed. A joining player waits in the same
  hold as when no world is bound, logged once as `Cannot allocate a spawn for <player>:
  data.yml could not be read`, and is allocated without having to act again once storage
  recovers. This includes returning players, since no record of their plot can be read.
* Operators with `spiralgenesis.admin` are told in chat when they join, with the name of
  the copy. `/sgen setspawn`, `allocate`, `reassign`, `protect`, `tp`, `info` and `structure`
  are refused with the same message; `setcenter`, `simulate` and `reload` still work.

To recover, repair `data.yml` or restore it from a backup, then run `/sgen reload`. A
reload that reads it clears the failure and allocates every held player. A reload that
still cannot read it says so to whoever ran it and logs the error again, but does not copy
the same file a second time.

---

## 8. Tuning with `/sgen simulate`

```
/sgen simulate 50
```

Runs 50 allocations against your live terrain (any count from 1 to 500) and reports
indices consumed per spawn,
fallback use, the range of surface heights chosen, and a breakdown of which rule rejected
what. It uses a throwaway counter, so the live spiral index never moves — but it *does*
generate chunks, so run it on a test world or somewhere you intend to pregenerate anyway.

Reading the output:

* **High index burn** — most cells are failing outright. Usually an ocean-heavy world;
  raise `max-candidates`, or move the origin onto a continent.
* **Mostly `ROUGH`** — `max-roughness` is too strict for mountainous terrain.
* **Mostly `LOW_SURFACE`** — `min-surface-y` is above much of your terrain.
* **Frequent fallbacks** — the scan is running out of attempts; raise `max-scan-attempts`,
  accepting the longer worst-case allocation time.
* **`unplaced` above 0** - a scan ran out of attempts with nothing safe to fall back on, so
  that sample placed nothing. Treat it as frequent fallbacks, more urgently.

CI runs this same command against a generated world and fails the build on regressions in
index burn, fallback use, or spawns below `min-surface-y`.

---

## 9. Sizing and world generation

Allocation generates chunks while it searches, so pregenerate with a tool such as Chunky
before opening the doors. On a server people already play on, read section 10 first: the
origin, and so the area to pregenerate, should be chosen around the existing builds.

| Expected players | Cell size | Minimum world radius | Chunky command |
| :--- | :--- | :--- | :--- |
| 20 | 500 × 500 | 2,000 blocks | `chunky radius 2000` |
| 50 | 500 × 500 | 3,000 blocks | `chunky radius 3000` |
| 100 | 500 × 500 | 4,500 blocks | `chunky radius 4500` |
| 50 | 1,000 × 1,000 | 6,000 blocks | `chunky radius 6000` |

Add headroom on worlds with a lot of ocean: skipped cells consume indices, so the spiral
reaches further out than the player count alone suggests. `/sgen simulate` will tell you how
much further.

Also check that your world border is larger than the radius you plan to fill.

---

## 10. Installing on an existing server

Nothing above changes on a server people already play on, except that the first start
with the plugin installed matters more. It decides who counts as an existing player, and
from that moment every new player is placed around whatever origin `config.yml` holds.
Set things up before that start rather than after it.

### What the first start does

* `plugins/SpiralGenesis/config.yml` is written from the defaults only if there is no file
  there. A `config.yml` you put in place before the first start is kept as it is, and any
  key you leave out of it takes its default.
* `installed-at` is recorded in `data.yml` as the time of that start (section 7). A player
  who first joined the server before it is an existing player and is left alone (section
  5). Anyone joining for the first time after it is a new player and is allocated a plot.
* The default origin is `(0, 0)` in the world named `world`. On most servers that is close
  to world spawn, which is usually where the oldest builds are.

That is why the quick start's order - start the server, then run `/sgen setcenter` -
leaves a gap on a live server. A new player who joins between the first start and
`setcenter` is allocated plot #0,0 around `(0, 0)`, and keeps it: moving the centre later
does not move anyone already allocated.

### Before the first start

1. **Write `config.yml` yourself, or keep new players out.** Create
   `plugins/SpiralGenesis/config.yml` before the first start, starting from the
   [default file](../src/main/resources/config.yml), and set `origin.world`, `origin.x`
   and `origin.z`. `origin.world` must name a loaded world exactly; if it does not,
   nothing is allocated until it does. If you would rather stand on the spot and run
   `/sgen setcenter`, turn the whitelist on before the first start instead, set the
   centre, then turn it off. `setcenter` sets only `origin.x` and `origin.z`, from where
   you stand or from the coordinates given; it never changes `origin.world`. If the
   spiral is not in the world named `world`, set `origin.world` in `config.yml` before
   the first start, or edit it and run `/sgen reload` before running `setcenter`.
   Whitelist existing players if they should keep playing meanwhile; they are left alone
   either way.
2. **Put the origin away from existing builds.** Allocation checks terrain and, where
   GriefPrevention is installed, existing claims: a spot whose `protection.size` square
   would overlap any claim is not chosen, with protection on or off (section 6). It does
   not look for builds nobody has claimed, so a spot on top of an unclaimed house is
   accepted if the ground passes the rules in section 3, and the new player respawns
   there. Without GriefPrevention, and on Folia, claims are not checked either. Plot #0,0
   is centred on the origin and each plot is `cell-size` blocks across. The first 9 plots
   fill a 3 x 3 block of cells centred on the origin, the first 25 a 5 x 5 block, the
   first 49 a 7 x 7 block, and so on outward. Skipped cells, whether for terrain or for
   claims, use up indices too, so the spiral reaches further than the player count alone
   suggests. Plan from the radius in section 9 and keep that whole square clear of
   anything you want left alone.
3. **Measure and pregenerate around the new origin.** With the origin set and the server
   still closed, `/sgen simulate` (section 8) reports how many indices each spawn uses on
   your terrain, which is the headroom to add. Pregenerate the area with, for example,
   `chunky center <x> <z>` followed by `chunky radius <blocks>`. Both generate chunks that
   do not exist yet; neither changes chunks that already do.
4. **Choose the trigger and protection before opening.** `allocation.trigger` is
   `FIRST_ACTION` by default, which is right behind a login plugin; `ON_JOIN` is only for
   online-mode servers and networks that authenticate at the proxy (section 5).
   `protection.enabled` is `false` by default. If you turn it on, read section 6 first.
   Allocation already keeps new spawns off existing claims, so a spawn square is only
   refused for overlapping one when that claim was made between choosing the plot and
   placing the player; the player keeps the spawn with no claim of their own, and the
   console says so at warning.
5. **Open the server.** Watch the console for the startup lines and for the first new
   player's allocation.

### What happens to the players already there

* **They are left alone.** No plot is allocated, no index is reserved, their bed or
  respawn anchor is kept, and they are not moved or gated. The console says so once per
  player per run, at info. When one of them dies with no bed or anchor, they respawn
  wherever the server would have sent them before the plugin was installed.
* **New players are placed as usual**, starting at plot #0,0.
* **`/sgen reassign <player>` gives an existing player a plot.** They must be online. It
  reserves a fresh index, teleports them to the new plot and claims the spawn square if
  protection is on. It also **replaces their respawn point with the plot, including a bed
  or respawn anchor they had set.** Tell them before you run it; sleeping in a bed or
  setting an anchor again afterwards takes precedence over the plot as usual.
* **`/sgen setspawn <player>` replaces the respawn point the same way**, bed or anchor
  included, for any player it is run on.
* **`/sgen allocate` refuses an existing player** and names `reassign` instead, so wiring
  it to a login plugin cannot place them by accident.

### Moving the centre after opening

`/sgen setcenter`, or a changed `origin` or `cell-size` followed by `/sgen reload`, takes
effect from the next allocation. Players already allocated keep their spawns. The new
geometry is a new spiral centre with its own counter, starting at index 0 around the new
origin, and any of its cells that overlaps a plot allocated around an earlier centre is
skipped (section 7), so new plots stay clear of old ones, at the cost of the skipped
cells. Choosing the origin and cell size before the first new player joins still keeps
the spiral in one piece.

---

## 11. Uninstalling

Removing the jar stops new allocations and nothing else. The respawn point of each player
it placed outlives it on every server. Spawn claims in GriefPrevention outlive it too, but
they exist only if `protection.enabled` was switched on with GriefPrevention running at
some point (section 6). A server that never did that, including one that has only ever
run on Folia or without GriefPrevention, has no spawn claims: skip to
[respawn points](#respawn-points).

If protection was on at any point, deal with the claims before you remove the jar,
because the command that releases them is part of the plugin.

### Releasing the spawn claims

**If protection is off now but was on earlier, switch it back on first.**
`/sgen release-all` refuses to run unless spawn protection is active at the moment it is
used, and says there are no spawn claims to release - even though the claims made while
it was on are still standing. Set `protection.enabled: true` and
`protection.provider: GRIEF_PREVENTION` again, with the same `protection.size` and
`protection.claim-as` the claims were made with, and run `/sgen reload`; switching it on
does not claim anything for existing players by itself. The provider matters as much as
the switch: `NONE`, or a misspelled name, which falls back to `NONE`, leaves protection
inactive with `enabled: true`. A claim is released only when it still matches the
configured square and ownership exactly (see below), so a different size leaves every one
of them standing, and under `ADMIN_CLAIM` a player's claim is reported as not ours.
`/sgen release-all` never releases claims made under `protection.claim-as: PLAYER_CLAIM`,
whatever the setting is now: it refuses under `PLAYER_CLAIM`, and passes over player
claims under `ADMIN_CLAIM`.

Under the default `protection.claim-as: ADMIN_CLAIM` every spawn claim is an
administrative claim, and players cannot abandon one. Without help an uninstall would be
one `/sgen reassign <player> release` per player, which also moves each of them to a new
plot on the way. Instead, run:

```
/sgen release-all
/sgen release-all confirm
```

The first form only says how many stored players it would cover and what it leaves alone;
nothing is released without `confirm`. It is gated on the existing `spiralgenesis.admin`
permission and adds no new permission node.

* **It covers the claim around each player's current plot, and only that.** Every
  release goes through the same check as `/sgen reassign <player> release` (section 6,
  "What `release` will and will not delete"), so a claim is deleted only when it is still
  exactly the square SpiralGenesis would create there today. Offline players are covered;
  their plot is read from `data.yml`.
* **It changes nothing in `data.yml`.** Every spawn record is kept, so a server that keeps
  the plugin after all still knows where everyone lives, and `/sgen protect` can put the
  claims back.
* **It does not freeze the server.** It works through `data.yml` in the same bounded
  slices per tick as `/sgen protect`, answers at once, and reports when it is done.
* **It refuses to run when protection is not active.** That includes Folia, where
  GriefPrevention does not run and SpiralGenesis has made no claims.
* **It refuses to run under `PLAYER_CLAIM`.** There each spawn claim belongs to its player
  and cannot be told apart from a claim they made themselves over the same square. Players
  can remove their own with `/abandonclaim`.
* **It stops if either of those changes while it runs.** Both are checked again before
  every entry, so a `/sgen reload` that switches to `PLAYER_CLAIM` or turns protection off
  part way ends the run; the entries it had not reached are counted as skipped.

The report counts every outcome, and each claim left standing is also listed in the server
log with its coordinates and owner:

```
Spawn claim release finished: 131 released, 4 not ours, 5 with no claim, 0 with no
GriefPrevention, 0 in unloaded worlds, 0 failed, 0 skipped, out of 140 stored spawns.
```

"Not ours" is a claim that no longer matches, most often because its owner resized it over
their house. "With no claim" is a plot that never had one, or whose claim was already
removed.

**What it cannot reach.** `data.yml` records each player's current spawn and nothing
about claims, so these are left standing and have to be removed with GriefPrevention's own
tools, such as `/deleteclaim` while standing in the claim:

* claims around plots a player left through an earlier `/sgen reassign` without `release`,
  or through `/sgen setspawn`. Their coordinates were printed when that happened;
* every spawn claim on a `PLAYER_CLAIM` server;
* claims made before `protection.size` or `protection.claim-as` was changed, which no
  longer match the square the check looks for and are reported as "not ours".

### Respawn points

SpiralGenesis does not clear respawn points, and uninstalling cannot. A respawn point is
stored in each player's own data file, which the plugin cannot change for a player who is
offline. So every player keeps their plot as their respawn point until they sleep in a bed,
set a respawn anchor, or have another point set for them. An admin can reset one with
`/spawnpoint <player>` at the new spot, or `/spawnpoint <player> <x> <y> <z>`.

Players who first joined before SpiralGenesis was installed were never given a plot
(section 5), so their respawn points are unaffected unless an admin ran `reassign` or
`setspawn` on them.

### Removing the plugin

With any spawn claims released, stop the server, remove the jar, and start it again.
`plugins/SpiralGenesis/`, holding `config.yml` and `data.yml`, is not read by anything else
and can be deleted or kept. Keeping it means a later reinstall picks up the same plots and
the same `installed-at`.

---

## 12. Testing checklist

Worth running once on a staging server before going live:

| Check | How | Expected |
| :--- | :--- | :--- |
| Sequential allocation | Join with 4 test accounts in sequence. | Plots at (0,0), (N,0), (N,N), (0,N) offsets. |
| Ocean skipping | Set the origin so a cell centre lands in deep ocean. | Cell skipped, next index allocated on dry land. |
| Bedrock first join | Connect a Bedrock client via Geyser/Floodgate. | Allocated and teleported on join. |
| Action gating | Connect a Java client with any login plugin installed. | No allocation until `/register` or `/login` completes. |
| Gate backstop | Connect, then stand still past `action-timeout-seconds`. | Allocated anyway, with a warning in the console. |
| Death and respawn | `/kill` with no bed set. | Respawn at your own plot, not world spawn. |
| Griefed plot | Pour lava on a player's plot, then `/kill` them. | Moved to another point in the same cell; index unchanged in `data.yml`. |
| Arrival re-check | Join with a new account and pour lava at its feet within 5 seconds of arrival. | About 5 seconds after arrival, moved to another point in the same cell. |
| Admin override | `/sgen setspawn <player> 1200 70 -400`. | Spawn and respawn point update immediately. |
| Visiting a griefed plot | Pour lava on a plot, then `/sgen tp <player>`. | Warned that it is no longer safe, and teleported there anyway. |
| Manual release | `/sgen allocate <player>` for a held player, then again. | Placed on the first call, "already has a plot" on the second. |
| Spawn plot structure | Set `structure.enabled: true`, `/sgen reload`, join with a new account. | The hut stands on the new plot, the player spawns inside it, and `/sgen structure <player>` reports it. |
| Arrival hint | Join as a new player with GriefPrevention and `protection.enabled: true`. | Action-bar coordinates, claim bounds and tool tip; claim edges drawn once; hint fades a few seconds after walking off. |

---

## 13. Where the code lives

All implementation is under `src/main/java/com/ninja6/spiralgenesis/`. The source is the
authoritative reference — this guide describes behaviour, not line numbers.

| Component | File | Responsibility | Section |
| :--- | :--- | :--- | :--- |
| Spiral math | `math/SpiralMath.java` | Index → grid and grid → world transforms | §2 |
| Allocation | `manager/SpawnManager.java` | Cell and candidate search, async probing, revalidation | §1, §3, §5 |
| Rejection reasons | `manager/RejectionReason.java` | The rule names reported by simulation | §3 |
| Simulation | `manager/SpawnSimulator.java` | `/sgen simulate` dry runs | §8 |
| Join lifecycle | `listeners/PlayerSpawnListener.java` | First-join and respawn hooks | §5 |
| Action gating | `listeners/PlayerActionGateListener.java` | Holds allocation until an uncancelled action | §5 |
| AuthMe fast path | `listeners/AuthMeHookListener.java` | Optional: allocates on AuthMe login | §5 |
| Bedrock detection | `hook/FloodgateHook.java` | Identifies Floodgate players | §5 |
| AuthMe bridge | `hook/AuthMeHook.java` | Detects whether AuthMe is installed | §5 |
| Persistence | `storage/YamlDataStorage.java` | Per-player registry in `data.yml` | §7 |
| Spawn protection | `protection/SpawnProtector.java` | The one place that asks a provider for anything | §6 |
| GriefPrevention claims | `protection/GriefPreventionProtectionProvider.java` | Creates and releases the spawn claim | §6 |
| Provider selection | `protection/ProtectionProviders.java` | Picks the provider, or the no-op | §6 |
| Protection backfill | `protection/SpawnProtectionBackfill.java` | `/sgen protect`, a bounded slice per tick | §6 |
| Claim release | `protection/SpawnClaimRelease.java` | `/sgen release-all`, a bounded slice per tick | §11 |
| Commands | `commands/SpiralCommand.java` | `/sgen` command tree and permissions | — |
| Configuration | `config/PluginConfig.java` | `config.yml` parsing, clamping, validation | §3, §4 |
| Spawn plot structures | `structure/SpawnStructures.java` | Loads the template, checks the placement rules, places once per plot | Spawn plot structures |
| Template geometry | `structure/Placement.java` | Rotation, offset and footprint of a template on a plot | Spawn plot structures |

Unit tests for the maths and configuration logic live under
`src/test/java/com/ninja6/spiralgenesis/`.

## Spawn plot structures

SpiralGenesis can place a small structure on each new spawn plot, from a vanilla structure
file (`.nbt`) the server provides: a landmark that marks the plot in the world and gives a
first shelter. It is off by default (`structure.enabled: false`) and changes nothing until
it is switched on.

Three templates ship in the jar and are copied to `plugins/SpiralGenesis/structures/` on first
start, and only when absent, so an edited copy is never overwritten:

| File | Size (W x H x L) | Spawn spot (`structure.offset`) | Needs `protection.size` |
| :--- | :--- | :--- | :--- |
| `spawn-hut.nbt` (default) | 7 x 6 x 7 | 3, 1, 3: centre of the floor | 7 or more; fits the default 9 |
| `spawn-tower.nbt` | 9 x 19 x 9 | 3, 1, 4: beside the ladder | 11 or more |
| `spawn-marker.nbt` | 3 x 7 x 3 | 1, 1, 1: centre of the floor | 3 or more; the template for small claims |

The hut is a cobblestone room with a full floor, doors east and west, a bed and a wall
torch. The tower is a cobblestone column with a ladder up to an enclosed room with a bed,
and torches on the column. Its spawn spot is beside the column rather than under it, one
block off the template's centre, so its blocks reach five blocks east of the spawn and it
needs an 11x11 square around it. The marker is a 3x3 open spiral of cobblestone slabs
around a central column with a bed and a torch on top, centred on the spawn, so it fits
even the smallest claim (`protection.size: 3`). Being open-sided, it stores every air cell
in its box, so terrain inside the box is cleared and cannot block the spawn or the steps.
The hut and tower are lit so no hostile mob can spawn inside. All three contain no
entities and no container contents, and are saved at data version 3700 (1.20.4), so they
load on every supported version. They are original work for this project and ship under
the repository licence; the source schematics and the conversion script are in
[`tools/structures/`](../tools/structures/README.md).

### When and how often

* **Once per plot**, on its first allocation, and on the fresh plot `/sgen reassign` gives.
  The placement is recorded in `data.yml` under the plot (see below), so respawns, a
  reassignment, reloads and restarts never place it again.
* **Never removed or rebuilt.** Releasing a plot, reassigning its player, lowering
  `protection.size` or switching structures off leaves a placed structure standing. The
  player may have changed it; it is theirs.
* **After the plot is settled.** The storage write has succeeded and the claim step has
  returned before anything is placed. The blocks are then placed on the thread that owns the
  plot's region (Folia), once its chunks are loaded, a few plots per tick within the same
  budget as `/sgen protect`. Those chunks carry a SpiralGenesis plugin chunk ticket from
  when they are loaded until the placement succeeds or is skipped, so a plot with nobody
  near it stays loaded meanwhile; the tickets are removed however it ends.
* **Never in the way.** A plot where the structure does not fit is skipped with one log
  line, `No structure placed on plot #0,4 for <player>: <reason>.`, and the player keeps
  their plot and spawn exactly as allocated. A skipped plot is not retried by itself; an
  operator can place it with `/sgen structure <player> place`.

### Placement rules

1. **The floor replaces the ground.** The template's bottom layer goes where the block the
   player stands on is, so the spawn is one block above it. Template blocks replace natural
   terrain: dirt, grass, stone, sand, gravel, leaves, logs, plants and snow.
2. **Never replaced:** bedrock, and any block with a block entity (chests, barrels,
   furnaces, signs, spawners, beds and so on). If one is where the template would place a
   block, the plot is skipped.
3. **Outside air leaves terrain alone.** Positions the file does not store, which for the
   shipped templates is all the air around the building, are not touched: trees, hills and
   anything else around it stay as they are, except in front of the doors (rule 6).
4. **Enclosed air clears.** Air stored inside rooms is placed, so grass, flowers, leaves or
   a hillside inside the room are cleared and the room is usable.
5. **Slopes:** where the ground under the floor is missing, `structure.terrain: SKIP` (the
   default) skips the plot, and `FOUNDATION` fills straight down from the floor to the
   ground with `structure.foundation-block`, at most `structure.foundation-depth` blocks
   (8 by default). Deeper than that, the plot is skipped.
6. **Doorways are cleared.** With `structure.clear-doorways: true` (the default), the two
   blocks in front of every door the template contains, on the outside of the building and
   after rotation, are cleared once the template is placed, so a door never opens into a
   hillside, a log or a bush. A door between two rooms of the template has no outside and
   is left alone. Only natural terrain is cleared (soil, stone, sand, gravel, clay,
   terracotta, snow, natural logs, leaves and plants). Sand, gravel, plants and snow
   resting on a cleared block are cleared with it, so nothing falls in or is left
   floating, up to the first block the template itself places. Anything else there,
   such as a block a player placed, a block entity or water, leaves that doorway exactly as
   it is: it is named after `Doorways left as they are:` in the `/sgen structure` dry run
   and in the placement's log line, and the structure is placed anyway. A doorway outside
   the `protection.size` square or the player's claim, or in someone else's claim, is left
   and named the same way. Under `structure.terrain: FOUNDATION`, a doorway with no ground
   under it also gets a landing of `structure.foundation-block`, level with the floor and
   built down to the ground within `structure.foundation-depth`; past that it has no
   landing and is named. No steps are built: ground one block above or below the floor is
   walkable as it is. `structure.clear-doorways: false` leaves the outside of every door
   untouched, as rule 3 describes.
7. **Height:** a template that would reach past the world's build height, or below its
   floor, is skipped.
8. **Claims:** every block has to be inside the `protection.size` square around the spawn,
   whether protection is on or not, since that is also the square allocation keeps clear of
   other claims. When protection is active it also has to be inside the player's actual
   claim at the spawn, as GriefPrevention reports it just before placing; a claim resized
   smaller since it was made skips the plot. It must never reach into a claim that is not
   the player's.
9. **The spawn stays safe.** After placing, the spawn is checked with the same rule a
   stored spawn is held to on respawn, and its feet and head blocks must be clear. If it
   fails, every changed block is put back and the plot keeps its spawn.

`structure.rotation` turns the template per plot: `NONE` (the default), `RANDOM` (one of the
four quarter turns) or `FACING_CENTRE`, which turns the template's west side (negative X)
toward the plot's spiral centre. Build a custom template with its entrance on the west side
if you use `FACING_CENTRE`. The spawn spot turns with the template, so the player always
stands where `structure.offset` says.

### Building your own

1. **Build it** anywhere, keeping the footprint within `protection.size` (9x9 by default)
   measured around the block the player will stand in; leaving a block or two of margin is
   recommended. Light the inside so mobs cannot spawn, make sure the player cannot be
   trapped, and leave out entities and container contents.
2. **Save it with a structure block.** `/give @s structure_block`, place it, set it to SAVE
   mode, name it (for example `myhut`), set the relative position and size to cover the build
   (up to 48x48x48), and press SAVE. The file is written to
   `<world>/generated/minecraft/structures/myhut.nbt`. Only the positions you build are
   stored; any air inside the box is stored too, so fill the surrounding air with structure
   void if it should leave terrain alone. An open-sided build, such as the shipped marker,
   is the opposite case: store all its air, so terrain inside the box cannot block the spawn
   or the way up.
3. **A WorldEdit schematic** (`.schem`) is not read directly. Convert it in game: paste it
   into a flat test area with `//schem load <name>` and `//paste`, then save that area with a
   structure block as in step 2. No other tool is needed. The shipped templates were
   converted with `tools/structures/schem_to_nbt.py` instead, which leaves out the air around
   a building; its `--keep-all-air` option stores every air cell in the box, for open-sided
   builds like the marker.
4. **Install it.** Copy the `.nbt` into `plugins/SpiralGenesis/structures/`, set
   `structure.file: myhut.nbt`, set `structure.offset` to the block the player should stand
   in relative to the template's origin (the structure block's corner, which is 0, 0, 0; the
   layer below it is the floor), set `structure.enabled: true` and run `/sgen reload`.
   `structure.file` is a plain file name in that folder; a path is refused.
5. **Check it.**
   * At startup and on every `/sgen reload` with `structure.enabled: true`, the log says
     `Spawn plot structure: myhut.nbt (needs a 7x7 square; protection.size 9) ...` when it
     fits. If its blocks reach further from the spawn spot than `protection.size` allows, a
     warning names both sizes and says structures will be skipped. A missing, unreadable or
     empty file is one warning too. Nothing is logged per player, and allocation is never
     affected.
   * `/sgen structure <player>` tries the template on one player's plot without changing
     anything and says whether it would be placed, or why not. It works with
     `structure.enabled: false`, so you can try a template before switching it on.
     `/sgen structure <player> place` then places it on that plot.
   * A plot whose actual claim is too small, or whose spawn would not be safe, is skipped with
     a log line rather than failing allocation.
6. **Versions.** A template saved on your server's version works there and on later
   versions, not on older ones: the server upgrades older structure data when it loads it but
   cannot read data saved by a newer version. The shipped templates are saved on 1.20.4 so
   they work on every supported version.
7. **What never happens.** A structure is placed once per plot on first allocation, never
   placed again, and never removed when a plot is released, its player is reassigned or the
   size is lowered.

As a worked example with a known-good file, switching to the shipped tower on a 9x9 claim
logs that it needs 11x11; set `protection.size: 11` (new claims only, see section 6) and
`structure.offset` to `x: 3, y: 1, z: 4`, then `/sgen reload`.

### `/sgen structure`

| Command | Does |
| :--- | :--- |
| `/sgen structure <player>` | Reports the structure recorded on the player's plot, if any. Without one, runs every placement rule as a dry run and says whether the configured template would be placed. |
| `/sgen structure <player> place` | Places the configured template on that plot now, under the same rules. Refused when the plot already has a recorded structure. |

Both work for offline players, from their stored record, and need `spiralgenesis.admin`
like every other admin subcommand; there is no separate permission node. A point set with
`/sgen setspawn` is on no spiral plot and gets no structure. Both are refused while
`data.yml` cannot be read.

The verdict comes a tick or more after the command, once the plot's chunks are loaded. A
dry run that would not place the template says
`Would not place a structure on plot #0,4 for <player>: <reason>.`; `place` says
`No structure placed on ...` as on allocation. The verdict of both is also written to the
console log, which is the only place to read it when the command was sent over RCON: the
RCON reply holds only the lines sent before the verdict.

### What `data.yml` records

```yaml
structures:
  '0':            # spiral centre
    '4':          # plot index on it, here plot #0,4
      file: spawn-hut.nbt
      world: world
      x: 497      # the template's origin after rotation; y is its floor layer
      y: 71
      z: -3
      rotation: NONE
      placed-at: '2026-10-20T10:15:00Z'
      player: JavaCrafter
```

The table is keyed by plot, not by player, so a plot keeps its record when its player is
reassigned. It was added after 1.0.0-beta.1 without changing anything that version writes.
1.0.0-beta.1 does not read it and keeps it unchanged when it saves, because it writes back
the whole file it loaded, so rolling back to it is safe. Under 1.0.0-beta.1 no structures
are placed, and plots it allocates have no record.

## Player plot information

`/sgen me` lets a player inspect their own stored plot without administrative access.
It reports block coordinates, horizontal distance in the same world, whether their
current respawn point is the plot, and actual claim bounds and named permissions.
A bed or respawn anchor can replace the plot as their respawn point. No teleport is
provided. `/sgen info <player>` includes the same claim inspection for operators;
coordinates round down correctly on negative axes.

`spiralgenesis.me` defaults to true and is a child of `spiralgenesis.admin`. Operators
can deny it to ordinary players without changing administrative permissions. Every
administrative subcommand, help entry and completion remains admin-only. Ordinary
players see only `me`.

Inspection works even when `protection.enabled` is false. It reads the most specific
claim at the stored spawn column, including subdivisions and inherited named trust
where allowed. Public trust alone does not make a claim the player's. A claim clipping
only an edge of the configured square is not a claim at the spawn. Bounds are the
current inclusive X/Z bounds, not a reconstruction from `protection.size`. Missing
claims and unavailable information are separate states. GriefPrevention absent or
disabled, Folia, an unloaded world or a failed lookup means information is unavailable.
Inspection does not alter claims or trust.

Automatic plot notices follow successful allocation, owed placement after a
disconnect, reassignment and changed spawn coordinates. Claim notices follow creation
or repaired access, using inspection rather than assuming a successful trust grant.
Unchanged claims and teleport retries do not repeat claim notices. Backfill notifies
online players outside its claim-processing work; offline players can use `/sgen me`
when they return. Failed storage writes send no notices. Automatic notices omit claim
text when inspection is unavailable; explicit inspection states this limitation.

### Message configuration

All new messages are in `messages` in `config.yml` and reload with `/sgen reload`.
Existing configurations use bundled defaults for missing keys. An empty template
suppresses that line. Legacy `&` colour codes are supported; no hover or click
interaction is required, so the text is usable through Geyser.

| Setting or placeholder | Meaning |
| --- | --- |
| `messages.allocation-notices` | Automatic plot notices, default true |
| `messages.claim-notices` | Automatic creation/access-repair notices, default true |
| `{world}`, `{x}`, `{y}`, `{z}` | Stored world and floored block coordinates in `plot` |
| `{distance}` | Rounded horizontal block distance in `distance` |
| `{player}` | Player whose claim access is shown, in claim templates |
| `{width}`, `{depth}` | Actual inclusive dimensions in claim templates |
| `{min_x}`, `{max_x}`, `{min_z}`, `{max_z}` | Actual inclusive claim bounds |
| `messages.arrival.enabled` | Arrival hint in the action bar, default true |
| `messages.arrival.show-claim-edges` | Draw the claim's edges once on arrival, default true |
| `messages.arrival.linger-seconds` | How long the hint stays after the player first moves, default 5 |
| `messages.arrival.max-seconds` | Hard cap on the hint, default 30 |
| `{tool}` | GriefPrevention's `config_claims_investigationTool`, in `arrival-tip` |

Neither automatic switch disables `/sgen me` or operator inspection. Build access
includes containers and beds; trust commands appear only with named Manage access.
A trusted player on someone else's player-owned claim is not described as its owner.
The boundary warning refers only to this claim; surrounding land may have other
protection. Administrative spawn permissions do not allow resizing, subdivision or
abandonment.

### Arrival hint

Each arrival at the stored plot starts a hint in the action bar: first allocation,
placement owed after a disconnect, reassignment, and a respawn routed to the plot. A
bed or anchor respawn, a teleport retry and a refused storage write start nothing, and
neither does a teleport that did not complete. The hint is re-sent about once a second
on the player's own scheduler, so it stays readable through Geyser.

It is built from three templates joined with a space: `arrival-plot` always, and
`arrival-claim` and `arrival-tip` only when inspection finds a claim of the player's at
the spawn column. With no claim of theirs, or with inspection unavailable, the hint
shows the coordinates alone and suggests no protection. The tip names the item set in
GriefPrevention's `config_claims_investigationTool` (a stick by default) and is left
out if that cannot be read. A blank template is skipped.

The hint stays while the player is in the block column they arrived in; turning and
moving up or down within it do not count. After their first move out of it, it stays
for `linger-seconds` and then stops, and it never runs longer than `max-seconds`, so a
player who goes idle is not left under it. Quitting, dying and changing world end it,
and a new arrival replaces a running hint rather than adding another. Moving the plot
with a command ends it at the next refresh.

With `show-claim-edges` on, the claim's edges are drawn once on arrival using
GriefPrevention's own boundary visualisation, seen only by that player. This is
skipped silently on Folia, without GriefPrevention, or if GriefPrevention throws.
The switches and timings are independent of `allocation-notices` and `claim-notices`
and are read at each arrival, so `/sgen reload` applies them to the next one.

On Folia a death respawn through an intact plot respawn point fires no event the plugin
can see, so no hint follows it there; a respawn whose point had failed and that the
plugin routes back to the plot does show one.
