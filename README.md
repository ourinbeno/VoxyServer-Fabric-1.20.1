# VoxyServer — Fabric 1.20.1 Port

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL%203.0-blue.svg)](LICENSE)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.20.1-green.svg)](https://minecraft.net)
[![Fabric](https://img.shields.io/badge/Fabric-0.17.2%2B-yellow.svg)](https://fabricmc.net)

**AI-ported fork of [PooSmacker/VoxyServer](https://github.com/PooSmacker/VoxyServer)** to Minecraft **Fabric 1.20.1**, compatible with [m3t4f1v3/voxy](https://github.com/m3t4f1v3/voxy) `mc_1201` branch (Voxy 0.2.14-alpha).

> ⚠️ **AI Port Notice**: This mod was ported from MC 1.21.11 → 1.20.1 by Claude (Anthropic) via Reasonix, with manual review and testing. The original author is **PooSmacker**. All original functionality is preserved.

## Features

- **Server-side chunk voxelization** — chunks are automatically converted to LOD data when loaded
- **LOD streaming** — spiral outward from player position, pushing LOD sections to connected Voxy clients
- **Dirty block tracking** — block changes trigger automatic re-voxelization and push
- **World import** — `/voxyserver import existing all` bulk-imports existing region files
- **Configurable** — radius, rate limits, thread count, tick interval (see `config/voxyserver.json`)

## Requirements

| Component | Version |
|-----------|---------|
| Minecraft | 1.20.1 |
| Fabric Loader | ≥ 0.17.2 |
| Fabric API | ≥ 0.92.6 |
| Voxy | 0.2.14-alpha ([m3t4f1v3/voxy](https://github.com/m3t4f1v3/voxy) `mc_1201` branch) |
| Java | ≥ 17 |

## Installation

1. Download `VoxyServer-1.0.0-1.20.1.jar` from [Releases](../../releases)
2. Place the jar in **both** server **and** client `mods/` folders
3. Ensure Voxy 0.2.14-alpha is installed on the client
4. Start the game/server

## Commands

```
/voxyserver import existing all          — import all dimensions with region files
/voxyserver import existing current      — import current player dimension
/voxyserver import existing dimension <id> — import specific dimension
/voxyserver import existing status       — show import progress
/voxyserver import existing cancel       — cancel active import
```

## Configuration

Config file is generated at `config/voxyserver.json` on first run.

| Setting | Default | Description |
|---------|---------|-------------|
| `lodStreamRadius` | 256 | LOD streaming radius in chunks |
| `maxSectionsPerTickPerPlayer` | 100 | Max sections sent per player per tick |
| `sectionsPerPacket` | 50 | Max sections bundled per network packet |
| `generateOnChunkLoad` | true | Voxelize chunks as they load |
| `tickInterval` | 5 | Server ticks between streaming cycles |
| `workerThreads` | 3 | Voxy worker threads |
| `dirtyTrackingEnabled` | true | Re-voxelize on block changes |
| `dirtyTrackingInterval` | 40 | Ticks between dirty flushes (~2 seconds) |
| `debugTrackingEnabled` | false | Output stats to console |
| `debugTrackingInterval` | 200 | Stats dump interval |

## Building from Source

```bash
# 1. Build Voxy dependency
git clone -b mc_1201 https://github.com/m3t4f1v3/voxy.git
cd voxy && gradlew build && cd ..

# 2. Copy Voxy jar
mkdir -p VoxyServer-Fabric-1.20.1/libs
cp voxy/build/libs/voxy-0.2.14-alpha.jar VoxyServer-Fabric-1.20.1/libs/voxy-1.20.1.jar

# 3. Build VoxyServer
cd VoxyServer-Fabric-1.20.1
gradle build --no-daemon
# Output: build/libs/VoxyServer-1.0.0-1.20.1.jar
```

## Port Changes (1.21.11 → 1.20.1)

| Original (1.21.11) | Ported (1.20.1) |
|---------------------|-----------------|
| `CustomPacketPayload` + `StreamCodec` | `Identifier` + `FriendlyByteBuf` direct |
| `PayloadTypeRegistry` | `ServerPlayNetworking.registerGlobalReceiver` |
| `RegistryFriendlyByteBuf` | `FriendlyByteBuf` (Netty) |
| `registryAccess().lookupOrThrow()` | `registryAccess().registryOrThrow()` |
| `BuiltInRegistries.BLOCK_STATE` | `Block.BLOCK_STATE_REGISTRY` |
| `player.serverLevel()` | `(ServerLevel) player.level()` |
| `level.dimension().identifier()` | `level.dimension().location()` |
| `chunk.getMinSectionY()` | `chunk.getMinSection()` |

## License

This project is licensed under **GNU General Public License v3.0 (GPL-3.0)** — same as the original [PooSmacker/VoxyServer](https://github.com/PooSmacker/VoxyServer).

See [LICENSE](LICENSE) for full text.

## Credits

- **Original author**: [PooSmacker](https://github.com/PooSmacker) — [VoxyServer](https://github.com/PooSmacker/VoxyServer)
- **Voxy mod**: [MCRcortex](https://github.com/MCRcortex/voxy) / [m3t4f1v3](https://github.com/m3t4f1v3/voxy) (1.20.1 fork)
- **AI Port**: Claude (Anthropic) via Reasonix, 2026
