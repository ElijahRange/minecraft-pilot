# Minecraft Pilot

Three client-side Fabric mods for **Minecraft 26.4.1** that play for you.

| Mod | Command | What it does |
| --- | --- | --- |
| **TaskPilot** | `/pilot` | Chops wood, digs sand and calcite, farms, mines ores, clears whole chunks down to bedrock, clears end cities, mines obsidian in the End, enchants whole sets of gear at an enderman farm |
| **SchematicPilot** | `/builder` | Builds a Litematica `.litematic` file in survival and gathers what it needs, also from far away with an elytra |
| **Pilot Menu** | press `V` | A menu to click through for everything the other two can do |

They work alone or together. TaskPilot and SchematicPilot never run at the same time.

**These mods cheat.** They dig several blocks at once, fall without damage, fly with an elytra without rockets, and can look for ore through the ground. Many servers forbid that and ban for it. Only use them where everybody who plays there has agreed to it.

## Install

You need Minecraft 26.4.1, [Fabric Loader](https://fabricmc.net/) 0.20.1 or newer, [Fabric API](https://modrinth.com/mod/fabric-api) for 26.4.1 and Java 25. The mods are plain Java, so they should run on Windows, macOS and Linux. So far they have been played on Windows and macOS.

1. Download the three `.jar` files from the [latest release](../../releases/latest).
2. Put them into the `mods` folder of your Minecraft profile, together with Fabric API.
3. Start the game and press `V`.

Litematica is not needed for building, but it helps you to see where a schematic will stand.

## Keys

| Key | Does |
| --- | --- |
| `V` | Opens and closes the menu |
| `K` | Stops TaskPilot |
| `J` | Stops SchematicPilot |
| `N` | Fast breaking when you dig by hand, on or off |

All of them can be changed in Options, Controls.

## TaskPilot

| Command | What it does |
| --- | --- |
| `/pilot wood [logs]` | Chops trees and replants them |
| `/pilot sand [count]`, `/pilot calcite [count]` | Digs sand in a desert, or the calcite around you |
| `/pilot mine <ore> [count] [xray]` | Mines an ore. With `xray` it digs straight to ore hidden in the loaded chunks |
| `/pilot mine netherite [count] [xray]` | Mines ancient debris in the Nether |
| `/pilot portal` | Brings you back from mining in the Nether, along the way you came, to the portal nearest to where you started. Stops in front of it |
| `/pilot chunk`, `/pilot chunk start` | Shows what clearing this chunk takes, or clears it |
| `/pilot chunks <wide> <deep>`, `/pilot area <x1> <z1> <x2> <z2> [start]` | The same for several chunks |
| `/pilot up` | Digs straight up to the surface, around lava |
| `/pilot obsidian [count]` | In the End, once the dragon is dead: hollows out the obsidian pillars and packs the obsidian into the shulker boxes you carry |
| `/pilot farm [width] [length] [crop]`, `/pilot harvest` | Builds a farm, or picks and replants ripe crops |
| `/pilot end seed <seed>`, `/pilot end start`, `/pilot end home` | Finds end cities by the seed, clears them, flies back |
| `/pilot pack on\|off` | Packs what it digs into the shulker boxes you carry |
| `/pilot afk on\|off` | Stays online while you are idle, with a quick sneak on the spot every four minutes. On from the start |
| `/pilot cheat [<name> on\|off]` | Lists the cheats, or switches one |
| `/pilot enchant`, `/pilot enchant start` | At an enderman farm: shows what your gear still lacks, or stays there, kills endermen and enchants until everything is maxed, one whole set after the other |
| `/pilot enchant extras [on\|off]` | Also wants Thorns III on armor and Knockback II on the sword. Off from the start, because both take long and not everybody likes them |
| `/pilot status`, `/pilot stop`, `/pilot help` | |

For clearing chunks, put a bed and a chest with spare pickaxes beside the pit. With an elytra in the bag it flies out of the pit and back.

In end cities it also takes along every ender chest that stands there and keeps them in the inventory. It needs a Silk Touch pickaxe for that; without one it leaves them standing and says so. It can't tell whether another player put one there.

### Maxing gear at an enderman farm

`/pilot enchant start` stands where you hit the endermen, kills what comes within reach and spends the experience until your gear has everything it can have. It never leaves its place, so these have to be within reach of it:

- an enchanting table with 15 bookshelves,
- an anvil (spare anvils in the chest: they wear out),
- a grindstone, which turns useless books and bad enchantments back into plain ones,
- one or more chests or barrels with lapis lazuli, plain books and food.

What you wear and carry comes first and stays with you. After that it takes the diamond and netherite gear out of the chests, one set at a time (sword, four pieces of armor, two pickaxes, axe, shovel, hoe), and packs each finished set into an empty shulker box of its own. Put one empty shulker box into the chest for each set, and leave a free block right beside or above you where it can put the box down, with no hopper under it.

It works out beforehand what the table will give, so it only pays for what is worth it. No table gives Mending, Swift Sneak or Soul Speed: put those books into the chest yourself, or it says at the end which ones are missing and goes on when you have brought them.

For one set of ten pieces from nothing it needs roughly 30,000 points of experience (about 6,000 endermen), 6 to 8 stacks of lapis lazuli, half a stack of books, 3 anvils, and from you 10 Mending books, one Swift Sneak III and one Soul Speed III. Luck changes that a lot, so bring more lapis than that.

## SchematicPilot

1. Put the `.litematic` file into the `schematics` folder of your Minecraft folder.
2. `/builder load <name>`
3. `/builder at <x> <y> <z>`: where the corner with the lowest x, y and z goes. Or stand there and type `/builder here`.
4. `/builder preview` and `/builder show` to check. Neither changes anything. **Everything inside the bounds that is not part of the schematic gets cleared.**
5. Look at a chest it may use and type `/builder chest add`.
6. `/builder start`

`/builder stop` or `J` stops it. `/builder start` carries on, also after restarting the game.

| Command | What it does |
| --- | --- |
| `/builder rotate <0\|90\|180\|270>` | Turns the schematic |
| `/builder swap <block> <other>` | Uses another block instead |
| `/builder seed <number>` | Tells it the world seed. With an elytra it then flies to wherever the land has what the build takes |
| `/builder blacklist [add\|remove <item>]` | What it never fetches or makes, because you bring it |
| `/builder boxes`, `fast`, `stock`, `workshop`, `water` `<on\|off>` | How it works |
| `/builder mending [auto\|on\|off]` | Whether it looks after tools with Mending, see below |
| `/builder repair` | Hunts monsters nearby until everything with Mending is nearly full, also without a build. See below |
| `/builder cheat [<name> on\|off]` | Lists the cheats, or switches one |
| `/builder status`, `/builder help` | |

It gets most blocks of the Overworld and the Nether by itself. For black dye it hunts squid in rivers and seas. You bring wool, leather, whatever comes from the End, from a boss or from an ocean monument, honey, candles, froglights and blaze rods. When something is missing, it builds the rest and says what to put into a chest. Entities such as paintings, item frames and minecarts are left to you.

Give it food, armour, a sword and good tools. An elytra and a few empty shulker boxes save the most time.

### Tools with Mending

With `auto`, which is the default, this is on whenever you carry a tool or an elytra with Mending. Then the builder

- never uses such a tool up, throws it away or puts it into a chest. It keeps about a twentieth of the uses in reserve, and takes off armour that is about to break,
- takes the pickaxe with Silk Touch only where the block itself is needed, and the one with Fortune where that gives more,
- goes after monsters nearby when something is below a quarter, up to 40 blocks away, and holds the most worn thing in the other hand so that the experience mends it. Then it goes back to work. When there are no monsters it just goes on working.

It only goes after zombies, husks, skeletons, strays, bogged, parched and angry spiders that walk about freely. It leaves alone everything with a name, on a lead, in a boat, in a minecart, in a pen or near a spawner or hopper, and all animals, villagers and golems. It does not hit monsters of that kind back either when they attack: it goes out of their way, and when one keeps coming it tells you and works on. A sword is not used while somebody else stands beside the monster.

**Zombie villagers are never hit**, with or without a name, whatever the setting is: not on a hunt, not in defence, and not by a sword that is meant for the monster beside them. They can be healed. When one attacks, the builder gets out of its way and tells you.

**Repairing everything.** `/builder repair`, or "Repair my gear" on the builder's settings page in Pilot Menu, repairs all you have with Mending until it is nearly full (95 percent). It needs no build. `J` ends it. A build does the same by itself, with `auto` or `on`, for the elytra before a flight that it is too worn for, and for a pickaxe or shovel that it can't go on without.

- The most worn tool goes into the other hand, one after the other. Armour mends while it is worn. While it is safe, the elytra is worn in place of the chestplate. When health drops or a third monster comes close, the chestplate goes on again. Several things at a time are not faster: the experience is shared out between them.
- At the end the chestplate and whatever was in your other hand are back in their places, also after stopping, a death, a full bag or a lost connection. After those last ones it does that when you are back.
- It stays within 64 blocks of where it began, for an hour at most, and for a build for 20 minutes. By day it waits there for the night. Without food it does not begin, and it stops when the food is gone.
- An ordinary monster repairs about 10 uses. That makes about 40 for an elytra and about 200 for a netherite pickaxe, each from nearly broken.

**After the work** the builder keeps watch where it stands and defends itself, by day as well, until you walk or press `J`.

With `off` it treats those tools like all others, and only repairs when you ask for it. The same switch is in Pilot Menu as "Mending tools".

## Build it yourself

You need a JDK 25. Each folder is a Gradle project of its own.

```sh
sh gradlew -p taskpilot build
sh gradlew -p schematicpilot build
sh gradlew -p pilotmenu build
```

On Windows `gradlew.bat` instead of `sh gradlew`. The jar is in `<folder>/build/libs`.

## Change it while the game runs

All three mods can be replaced without closing the game, also in the middle of a job. Each jar carries a small fixed part for that, Pilot Live. The names below are for SchematicPilot; for the others it is `taskpilot` and `pilotmenu`.

1. Build the new version, with another `version` in `gradle.properties`.
2. Copy the jar to `pilot-live/schematicpilot.jar` in your Minecraft folder.
3. Write its SHA-256 checksum into `pilot-live/schematicpilot.order`. Capitals are fine, and so is what PowerShell makes of the file.

A build, a repair, clearing chunks, wood, calcite, sand and ores outside the Nether go on in the new version. It waits until any other job has ended. Pilot Menu changes as soon as its window is closed.

The game looks once a second. It changes when nothing is half done: the bot stands on the ground, no chest is open, and it is not on a trip or in a fight. If the jar and the checksum still don't fit together after half a minute, it says so. What came of it is said in the chat and stands in `pilot-live/schematicpilot.answer`: `CHANGED`, `REFUSED`, `WAITING`, `BACK`, and `OK` after a minute without a mistake. If the new version makes a mistake in that minute, the old one comes back by itself. A version that got its `OK` is also used after a restart, as long as it is newer than the one in `mods`.

| Command | What it does |
| --- | --- |
| `/live` | Shows which version is in |
| `/live back schematicpilot` | Goes back to the one before |

Still a restart: a new key, a new picture or translation, a change to `pilotlive` itself, and a new Minecraft or Fabric. Whoever can write into that folder decides what the game runs, just as with the `mods` folder. Nothing is downloaded and no port is opened. This has only been played on macOS so far.

For whoever changes the code: hook into the game only through `Host` in the `begin` of the `...Client` class. A job that can go on in another version says so in `Task.resumes`. Classes of the other mods come from `Live.type` and are never kept.

## Good to know

- Everything is made for 26.4.1 and has to be changed for other versions.
- The mods talk to nobody but the Minecraft server you play on.
- Settings, and what is known about each world (also the seed you typed in), are in the `config` folder of your Minecraft folder, in files that begin with `taskpilot`, `schematicpilot` and `pilotmenu`. Don't share those.
- Written with the help of Claude.

## Licence

[MIT](LICENSE). Not an official Minecraft product, and not approved by or associated with Mojang or Microsoft.
