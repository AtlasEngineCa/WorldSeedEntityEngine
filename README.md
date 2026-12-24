<div id="top"></div>

<div align="center">
  <a href="https://github.com/AtlasEngineCa/WorldSeedEntityEngine">
    <img src=".github/icon.png" alt="WSEE logo" width="120" height="120">
  </a>

  <h1>WorldSeed Entity Engine</h1>

  <p>
    <b>Blockbench models and animations for Minestom</b>
  </p>
</div>

<div align="center">

[![Contributors][contributors-shield]][contributors-url]
[![Stargazers][stars-shield]][stars-url]
[![Issues][issues-shield]][issues-url]
[![APACHE-2.0 License][license-shield]][license-url]

</div>

<div align="center">
  <img src=".github/gear-city-hero.webp" alt="A pit opens in the middle of an arena. The Gravewarden, a dark knight, climbs out of it sword first and raises his army. The Boilermaw, a brass machine with chimneys, stands beside him." width="860">

  <p>
    <a href="#install">Install</a> ·
    <a href="#quick-start">Quick start</a> ·
    <a href="https://github.com/AtlasEngineCa/WorldSeedEntityEngine/wiki/Demo">Demo</a> ·
    <a href="docs/api.md">API guide</a> ·
    <a href="docs/gpu-animation.md">GPU animation</a> ·
    <a href="https://github.com/AtlasEngineCa/WorldSeedEntityEngine/issues">Report a bug</a>
  </p>
</div>

## Major Features

- One entity per model using an entity shader
- Molang support
- Sounds and particles from Blockbench keyframes (with [ParticleEmitter](https://github.com/AtlasEngineCa/ParticleEmitter))
- Animation blending
- Accurate hitboxes
- Player emotes

## What is WSEE?

WorldSeed Entity Engine (WSEE) is a Java library for [Minestom](https://github.com/Minestom/Minestom) servers
which adds [Blockbench](https://www.blockbench.net) models to vanilla Minecraft.

A model is made of bones, which are the groups of cubes that an animation moves. Previous model rendering
techniques used one entity per bone - this new technique uses one entity per model.

303 animated models (19,905 bones) and one player:

| | WSEE on the GPU | One entity per bone |
| --- | ---: | ---: |
| Entities | **303** | 19,815 |
| Packets to the player | **8,100 per second** | 618,000 per second |
| Data to the player | **1.3 MB/s** | 20.8 MB/s |
| Server time per tick | **5.2 ms** | 34.9 ms |
| Frame rate at 4K | **107 fps** | 28 fps |

Measured on a Ryzen 7 9800X3D with an RTX 5070. The left column is the shader-compiled [render tier](#render-tiers), the
right one is WSEE's CPU mode.

<div align="center">
  <img src="docs/fps.svg" alt="Four line charts with 103, 303, 1,003 and 2,003 models, of which 1, 200, 400 and 700 have 91 bones. Packets per second to each player: shader-compiled 4,000, 8,100, 45,100 and 98,500, map texture 3,900, 12,200, 53,300 and 114,000, CPU 41,300, 618,000, 1.39 million and 2.54 million. Megabytes per second: shader-compiled 0.19, 1.3, 3.9 and 7.9, map texture 0.17, 6.6, 14.6 and 26.6, CPU 1.6, 20.8, 47.8 and 87.7. Frames per second at 4K: On a Ryzen 7 9800X3D with an RTX 5070: shader-compiled 608, 107, 34 and 15, map texture 576, 33, 5.4 and 1.4, CPU 441, 28, 5.3 and 1.5. On a Ryzen 9 5900XT with an RTX 5060 Ti: shader-compiled 680, 74, 27 and 12, map texture 711, 20, 2.7 and 0.9, CPU 390, 13, 1.8 and 0.8." width="860">
</div>

Modes explained below in [Performance](docs/performance.md).

## How it works

`minecraft:copper_golem_statue` takes any texture, including a map:

```json
{
  "type": "minecraft:copper_golem_statue",
  "texture": "minecraft:map/784322",
  "pose": "standing"
}
```

The map is bound to `Sampler0`. The server writes animation curves into the map's pixels, and the vertex shader
reads them to pose the model. See [How it works inside](docs/gpu-animation.md#how-it-works-inside).

## Demos

<table>
  <tr>
    <td colspan="2"><img src=".github/gear-city-street.webp" alt="Tinguards and a Boilermaw walk through a sunny shopping street" width="100%"></td>
  </tr>
  <tr>
    <td width="50%"><img src=".github/gear-city-battle.webp" alt="The battle in the arena: Tinguards run past, the two bosses fight behind them among soul flames" width="100%"></td>
    <td width="50%"><img src=".github/gear-city-arena.webp" alt="The Boilermaw strikes the Gravewarden, which sinks into the ground with its army" width="100%"></td>
  </tr>
</table>

## Install

You need:

- Java 25
- Python 3.9 or newer on the computer for the resource pack building

Add the WSEE repository to `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        maven("https://reposilite.atlasengine.ca/public")
        gradlePluginPortal()
    }
}
```

Then add the plugin and the library to `build.gradle.kts`:

```kotlin
plugins {
    java
    id("ca.atlasengine.wsee") version "14.0.0"
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

repositories {
    mavenCentral()
    maven("https://reposilite.atlasengine.ca/public")
}

dependencies {
    implementation("net.minestom:minestom:2026.12.17a-26.4.1")
    implementation("ca.atlasengine:wsee:14.0.0")
}
```

Make sure the plugin version and library version match!
[All versions](https://reposilite.atlasengine.ca/#/public/ca/atlasengine/wsee).

## Quick start

You will be building a walking golem in an empty world.

### 1. Add a model

Copy [`gem_golem.bbmodel`](src/test/resources/bbmodel/gem_golem.bbmodel) to `src/main/assets/bbmodels`.
Your own models can be `Bedrock Model` or `Generic Model` projects in Blockbench.

### 2. Build the resource pack

```shell
./gradlew wseeGpuPack
```

This writes the packs to `build/wsee/gpu-pack`. The first build also downloads Python packages and Minecraft's
shaders ([details](docs/gpu-animation.md#build-the-pack)).

### 3. Write the server

Save this as `src/main/java/Main.java`:

```java
import com.sun.net.httpserver.SimpleFileServer;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.LightingChunk;
import net.minestom.server.instance.block.Block;
import ca.atlasengine.multipart.ModelEngine;
import ca.atlasengine.multipart.ModelEntity;
import ca.atlasengine.multipart.pack.PackChooser;
import ca.atlasengine.multipart.pack.ResourcePackBundle;
import wsee.Models;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;

public class Main {
    public static void main(String[] args) throws Exception {
        MinecraftServer server = MinecraftServer.init();

        // Load your models once, before you spawn any.
        Path packDirectory = Path.of("build/wsee/gpu-pack").toAbsolutePath();
        ModelEngine.loadPack(packDirectory);

        // A flat stone world.
        InstanceContainer world = MinecraftServer.getInstanceManager().createInstanceContainer();
        world.setChunkSupplier(LightingChunk::new);
        world.setGenerator(unit -> unit.modifier().fillHeight(0, 40, Block.STONE));
        world.loadChunk(0, 0).join();

        // Offer the resource packs for download. This file server is only for testing
        // on your own computer.
        SimpleFileServer.createFileServer(new InetSocketAddress(8081), packDirectory,
                SimpleFileServer.OutputLevel.NONE).start();
        ResourcePackBundle packs = ResourcePackBundle.fromDirectory(packDirectory)
                .withUris(pack -> URI.create("http://127.0.0.1:8081/" + pack.file().getFileName()));

        // New players pick the pack for their computer, then enter the world.
        PackChooser.BlackScreenGate gate = PackChooser.blackScreenGate(
                MinecraftServer.getGlobalEventHandler(), world, new Pos(0.5, 40, 0.5),
                PackChooser.PackSender.of(packs), player -> player.sendMessage("Welcome!"));
        MinecraftServer.getCommandManager().register(gate.command());

        // Spawn the golem and make it walk on the spot.
        ModelEntity golem = new ModelEntity(Models.GemGolem.ID, world, new Pos(0.5, 40, 6.5, 180, 0));
        golem.animations().playRepeat(Models.GemGolem.Animation.WALK);

        server.start("0.0.0.0", 25565);
    }
}
```

### 4. Join

Run `Main` from the project folder and join `localhost` with Minecraft 26.4.1. A menu asks for the pack:

- **NVIDIA / AMD / Intel**: Windows and Linux
- **Apple Silicon**: Macs with an M-series chip
- **CPU mode**: older computers and the OpenGL backend. No shaders, slower in crowds.

### Why players choose

The packs hold the same models, but the shaders store their tables in two ways:

```glsl
const vec3 pivots[] = vec3[](vec3(0.0, 0.625, 0.625), ...);   // Apple Silicon
vec3 pivots[] = vec3[](vec3(0.0, 0.625, 0.625), ...);         // NVIDIA / AMD / Intel
```

With `const` tables, NVIDIA's driver reserves gigabytes of video memory. Without `const`, Macs draw the models 30 to
85 times slower. A server cannot see which graphics card a player has, so WSEE asks once. `/pack` opens the menu
again.

You can replace the menu with your own, such as an inventory or a web page:

```java
gate.withScreen((player, current, reason, chosen) -> {
    // Show your screen. When the player has picked:
    chosen.accept(PlayerRenderSettings.of(ShaderPackProfile.APPLE));
});
```

See the [full example](docs/gpu-animation.md#your-own-settings-screen). Choices are kept until the server stops, or
[in a file or database](docs/gpu-animation.md#remember-the-choice).

### Control the golem

`ModelEntity` is a Minestom `EntityCreature`. The model follows it and is removed with it.

```java
golem.animations().playOnce(Models.GemGolem.Animation.ATTACK); // then goes back to walking
golem.teleport(new Pos(4, 40, 6));
golem.remove();
```

`Models` is generated from your `.bbmodel` files, so a renamed animation gives you a compile error.

### Sounds and particles

Sound and particle keyframes in Blockbench play in step with the model:

- **Sounds:** `.ogg` files from your models folder, or any Minecraft sound.
- **Particles:** Minecraft's own, or effects made in [Snowstorm](https://snowstorm.app). With
  [ParticleEmitter](https://github.com/AtlasEngineCa/ParticleEmitter) they are drawn on the player's GPU, as one entity
  for each burst.

See [Sounds and particles](docs/api.md#sounds-and-particles).

### Cutscene cameras

```java
ModelEngine.spectate(player, camera);
ModelEngine.stopSpectating(player);
```

The player watches through the entity `camera`. Don't use Minestom's `player.spectate(...)`: models on the GPU can freeze
on the player's screen. See [Cutscene cameras](docs/api.md#cutscene-cameras).

## Docs

- **[API guide](docs/api.md)**: animations, hitboxes, seats, nametags, sounds, particles, emotes
- **[GPU animation](docs/gpu-animation.md)**: pack hosting, render modes, limits, troubleshooting
- **[Performance](docs/performance.md)**: benchmarks
- **[Wiki](https://github.com/AtlasEngineCa/WorldSeedEntityEngine/wiki)**: Blockbench setup, bone types, demo

## Render tiers

In `build.gradle.kts`:

```kotlin
wsee {
    models {
        zombie { shader() }     // tier 1
        skeleton { shader() }
        chest { cpu() }         // tier 3
    }
}
```

The render tier decides where a model is stored and how its movement reaches the player.

| Tier | Bones, shape and texture | Movement |
| --- | --- | --- |
| **1. Shader-compiled** | In the shaders of the resource pack | Animation curves in map data |
| **2. Map texture** (default) | In map data, sent by the server | Animation curves in the same map data |
| **3. CPU** | Item models in the resource pack, one display entity per bone | Entity packets for every moving bone |

<div align="center">
  <img src="docs/render-tiers.svg" alt="A column with three sections, filled with models. Tier 1, shader-compiled: zombie, skeleton, spider. For the 3 or 4 enemies that come in crowds. Each one adds to first load time. Tier 2, map texture, the default: dragon, wither, shopkeeper, pet, mount, golem, robot and any more. For bosses, NPCs, pets and anything else that moves. Tier 3, CPU: chest, sofa. For props that do not move." width="860">
</div>

| Tier | Use it for | Cost |
| --- | --- | --- |
| **1. Shader-compiled** | 3 or 4 common enemies in large crowds | Each one adds to first load time |
| **2. Map texture** (default) | Bosses, NPCs, pets, everything else that moves | Slower than tier 1 with hundreds of one model in view |
| **3. CPU** | Props that don't move | One entity per bone |

Spawn tier 3 models with `RenderMode.CPU`:

```java
new ModelEntity(Models.Chest.ID, world, position, RenderMode.CPU);
```

## Instance limit

```kotlin
wsee {
    models {
        zombie { shader(); maxInstances = 200 }   // up to 200 zombies per world
        dragon { maxInstances = 2 }
    }
    maxInstances = 64                             // every other model
}
```

`maxInstances` is the number of GPU slots a model has in one world. Each copy of the model on the GPU needs one slot. The
default is 64.

A copy reads its animation from a map. The map IDs of all slots are written into the resource pack when it is built, so
the server can't add slots while the game runs.

**You have to raise it for models that come in crowds.** With the default, there is no slot for zombie number 65:

| Render mode | Copy number 65 |
| --- | --- |
| `GPU_ONLY` (default) | `animations()` throws an exception |
| `AUTO` | Drawn on the CPU, one entity per bone |

**Lower it for models that are rare, such as bosses.** The pack contains files for all 64 slots of every model, and
each player's game loads all of them, used or not. In a pack of 200 models, 64 slots each take 0.5 GB more memory than 32.

See [Set the number of GPU slots](docs/gpu-animation.md#set-the-number-of-gpu-slots).

## Common questions

**Parts of my model are missing.**\
WSEE reads cubes only. Meshes and cubes that are hidden in Blockbench are left out.

**A bone is in the wrong place in CPU mode.**\
The middle of a bone's cubes can be at most 80 Blockbench units (5 blocks) from its pivot point. Move the pivot closer,
or split the bone. The GPU does not have this limit.

**The animation plays once and stops.**\
`playRepeat` only loops clips whose loop mode is set to loop in Blockbench.

**Hits and clicks on my model do nothing.**\
The model needs a [hitbox bone](https://github.com/AtlasEngineCa/WorldSeedEntityEngine/wiki/Bone-Types#hitbox). See [Hits and clicks](docs/api.md#hits-and-clicks).

**How large can a model be?**\
The cubes of one bone can span 192 Blockbench units (12 blocks) in each direction. Split anything larger into
several bones. The limit is from CPU rendering, and every pack holds a CPU version of each model for players in CPU mode.

**Does it work without the GPU pack?**\
Yes. See [Run without the GPU](docs/gpu-animation.md#run-without-the-gpu).

## Comparison with other engines

WSEE next to two other model engines. Model Engine and hephaestus also use one entity per bone.

| | [WSEE](https://github.com/AtlasEngineCa/WorldSeedEntityEngine) | [Model Engine 4](https://mythiccraft.io/index.php?resources/model-engine%E2%80%94ultimate-entity-model-manager-1-19-4-26-2.1213/) | [hephaestus-engine](https://github.com/unnamed/hephaestus-engine) |
| --- | --- | --- | --- |
| Server | Minestom | Paper | Paper, Minestom |
| Minecraft | 26.4.1 | 1.19.4 to 26.2 | 1.21.4 on Paper |
| Bones posed on the player's GPU | ✔️ | ❌ | ❌ |
| Entities for each animated model | 1, or one per bone in CPU mode | One per bone | One per bone |
| Sent while an animation plays | Curves, a few ticks ahead | The movement of every bone | The movement of every bone |
| Blending between animations | ✔️ | ✔️ | ✔️ |
| Molang in animations | ✔️ | With an add-on | In timeline keyframes |
| Sounds from Blockbench keyframes | ✔️ | Script keyframes that run MythicMobs skills | ✔️ |
| Particles from Blockbench keyframes | ✔️, made in [Snowstorm](https://snowstorm.app) and drawn on the GPU | Script keyframes that run MythicMobs skills | ❌ |
| Player skins on models | ✔️ | ✔️ | ✔️ |
| License | Apache 2.0 | Paid | MIT |

<div align="center">
  <a href="https://github.com/AtlasEngineCa/WorldSeedEntityEngine/wiki/Demo"><img src="https://img.shields.io/badge/Learn_about_the_demo-c8862a?style=for-the-badge" alt="Learn about the demo" height="40"></a>
</div>

<p align="right">(<a href="#top">back to top</a>)</p>

<!-- MARKDOWN LINKS & IMAGES -->
<!-- https://www.markdownguide.org/basic-syntax/#reference-style-links -->
[contributors-shield]: https://img.shields.io/github/contributors/AtlasEngineCa/WorldSeedEntityEngine.svg?style=for-the-badge
[contributors-url]: https://github.com/AtlasEngineCa/WorldSeedEntityEngine/graphs/contributors
[forks-shield]: https://img.shields.io/github/forks/AtlasEngineCa/WorldSeedEntityEngine.svg?style=for-the-badge
[forks-url]: https://github.com/AtlasEngineCa/WorldSeedEntityEngine/network/members
[stars-shield]: https://img.shields.io/github/stars/AtlasEngineCa/WorldSeedEntityEngine.svg?style=for-the-badge
[stars-url]: https://github.com/AtlasEngineCa/WorldSeedEntityEngine/stargazers
[issues-shield]: https://img.shields.io/github/issues/AtlasEngineCa/WorldSeedEntityEngine.svg?style=for-the-badge
[issues-url]: https://github.com/AtlasEngineCa/WorldSeedEntityEngine/issues
[license-shield]: https://img.shields.io/github/license/AtlasEngineCa/WorldSeedEntityEngine?style=for-the-badge
[license-url]: https://github.com/AtlasEngineCa/WorldSeedEntityEngine/blob/master/LICENSE
