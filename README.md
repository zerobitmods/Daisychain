# Daisychain

Fast, lag-friendly pipes for items, fluids, energy and redstone signals, built for big modpacks and busy servers.

Minecraft 26.1.2 · NeoForge 26.1.2.130+ (this branch) · NeoForge 1.21.1 on `main` · Forge 1.20.1 on `forge-1.20.1` · MIT license · version 1.8.2

## What it adds

- **Item, Fluid, Energy, Universal and Redstone pipes.** The Universal pipe carries items, fluids and energy at once, each at its own speed. The Redstone pipe carries an on/off signal with no loss. The Gas pipe and chemical filters arrive once Mekanism is out for 26.1.
- **Extract / Insert.** Sneak and right-click the pipe face connected to a machine with the Bloom Wrench to change its mode. Ordinary faces use channel 1. On faces with several channels, the wrench pauses or resumes them together.
- **8 numbered channels per face.** Only matching numbers connect. A Mixed face can Extract on one channel and Insert on another. In Advanced, you can name channels, open **All** for an overview or use **Copy** to duplicate a channel on the same face. Copies start off.
- **Send to** Near, Far or Robin (an even split), with a priority on every destination. Energy always splits evenly.
- **Send every** lets an Extract channel send less often than its upgrade allows, down to once every 2 minutes.
- **Filters** have 54 slots and match by item, item + data, tag or mod. Use a whitelist or blacklist, filter fluids or drag items from JEI.
- **Stock control** includes Batch size, Keep in source, Fill destination to and Max stock, per channel or per filter entry.
- **Redstone control** works on both Extract and Insert channels.
- **Five upgrades** (iron to nether star) and a **Settings Copier** that pastes onto one side or a whole network, with undo.
- **Facades:** one block + one item pipe makes 8. A covered pipe looks like its block and works as before; hold the wrench to see the pipes inside. Glass pane + item pipe makes transparent facades.
- **In-game guide** (with [GuideME](https://modrinth.com/mod/guideme) installed): hold G over any Daisychain item to open its page.

## Built to stay light

- Pipe blocks never tick. Each connected network is one object, rebuilt only when a pipe or connection changes.
- Neighbor inventories are cached, idle sides sleep, and chunks are never loaded by pipes.
- Every move runs in a NeoForge transaction and is kept only if both sides agree, so nothing is duplicated or lost. Moves between plain vanilla containers in the same tick share one transaction, which keeps busy chest networks cheap.
- Each dimension has a per-tick work budget (inventory calls and milliseconds). When it runs out, pipes wait a tick instead of lagging the server.
- Every speed and limit is in `config/daisychain-server.toml`.

## Compatibility

Daisychain uses NeoForge's standard item, fluid and energy capabilities (the 26.1 transfer API), so it works with any mod that uses them. [GuideME](https://modrinth.com/mod/guideme) is optional: install it to get the in-game guide and its guide book. JEI, Jade and FTB Ultimine are optional too. Mekanism support (the gas pipe and chemicals) waits for a Mekanism release for 26.1.

## Links

- Download: [CurseForge](https://www.curseforge.com/minecraft/mc-mods/daisychain) · [Modrinth](https://modrinth.com/mod/daisychain)
- Bugs and ideas: [GitHub issues](https://github.com/zerobitmods/Daisychain/issues)

## Installing

Put the Daisychain jar in the `mods` folder of the server and of every client. For the in-game guide, add GuideME in the same places.

## Building from source

You need Java 25.

```sh
./gradlew build       # the jar is written to build/libs/daisychain-<version>.jar
./gradlew runClient   # starts a development game with the mod loaded
```

## Commands

Operators (permission level 2) can use `/daisychain stats` to see how much work pipes are doing, `/daisychain lag [seconds]` to find the networks that cost the most, `/daisychain stuck [minutes]` to list faces with something to extract and nowhere to send it, `/daisychain network <x y z>` to inspect a network and `/daisychain version` to check the version. Every player can use `/daisychain undo` and `/daisychain redo` for the Settings Copier.

## License and credits

Code: MIT, see `LICENSE.txt`. Made by zerobit.
