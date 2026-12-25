# GPU animation

[README](../README.md) · [API guide](api.md) · [Performance](performance.md)

This guide is about the resource pack that animates models on the player's GPU. If you have not spawned a model
yet, start with the [quick start](../README.md#quick-start).

## GPU and CPU rendering

**Bones** are the groups of cubes that an animation moves. A **map texture** is the picture on an in-game map item.

With **CPU rendering**, there is one entity per bone, and the server sends every movement to every player.

With **GPU rendering**, there is one entity per model. The server writes the coming animation into a map texture, and the
resource pack's shaders move the bones on the player's GPU. The client is not modified.

The API is the same for both.

| | GPU | CPU |
| --- | --- | --- |
| Entities per model | One | One per bone |
| Joints in fast motion | Stay connected | Can separate between ticks |
| Network | Far fewer packets in crowds ([details](performance.md#packets-data-and-entities)) | Updates for every bone |
| Client frame rate | Higher in crowds | Falls with the number of bones |
| Player needs | The pack built from your models | The same pack, or one without shaders |
| Copies of one model | One for each [GPU slot](#set-the-number-of-gpu-slots), 64 per world by default | Unlimited |

Use the GPU for mobs and bosses. Use the CPU for props that don't move, because they send nothing
while they stand still.

## Build the pack

```shell
./gradlew wseeGpuPack
```

This needs the [Gradle plugin](../README.md#install) and your `.bbmodel` files in `src/main/assets/bbmodels`.

The computer that builds the pack needs Python 3.9 or newer. The plugin sets up the rest once, in
`~/.gradle/caches/wsee`:

- The Python packages `numpy`, `scipy` and `pillow`, if you don't have them.
- Minecraft's own shaders, which the pack is based on. They come from the 26.4.1 client in your
  Minecraft launcher, or from a copy downloaded from Mojang.

### Options

```kotlin
wsee {
    models {
        gemGolem {
            // Tier 1, for models that appear in crowds
            shader()
            // GPU slots: how many copies of this model can be on the GPU in one world, 1 to 1,024
            maxInstances = 200
        }
        // Tier 3, for models you spawn with RenderMode.CPU
        weapon { cpu() }
        // Not in the pack
        oldBoss { exclude() }
    }
    // GPU slots of every other model
    maxInstances = 64
    // The size you normally spawn models at
    scale = 1.0
    // Your own files to add to the pack, such as sounds, fonts and pack.png
    packTemplate = layout.projectDirectory.dir("src/main/pack")
    // The Python that builds the pack
    python = "/usr/bin/python3"
    // The Minecraft client jar to take the shaders from. Without this line, the plugin uses the jar of your
    // Minecraft launcher, or downloads it from Mojang.
    clientJar = file("/path/to/26.4.1.jar")
}
```

These are all the options. By default every model is drawn on the GPU. The names in `models` are those in
[`Models`](api.md#use-names-from-your-models-safely) with a small first letter: `Models.GemGolem` is `gemGolem`.

The GPU pack always writes its own `pack.mcmeta`, also when there is one in `packTemplate`.

To use another folder than `src/main/assets/bbmodels`, set it in `gradle.properties`:

```properties
wsee.models=bbmodels
```

### What you get

The folder `build/wsee/gpu-pack` contains:

| File | What it is for |
| --- | --- |
| `resource-pack.zip` | Players on Windows and Linux with NVIDIA, AMD or Intel graphics |
| `resource-pack-apple.zip` | Players on Macs with Apple Silicon |
| `resource-pack-legacy.zip` | Players on older computers or Minecraft's OpenGL backend |
| `render-pack.json`, `models/`, `assets/` | Read by the server |

The Apple pack has the same models with shader tables laid out for Apple's graphics driver
(30×–85× faster on M-series Macs, identical on AMD/Intel). The legacy pack has no shaders, so its
players see every model drawn with CPU rendering. All three packs work with the same server at the
same time.

## Load the pack

```java
ModelEngine.loadPack(Path.of("build/wsee/gpu-pack"));

// Drawn on the GPU.
ModelEntity golem = new ModelEntity(Models.GemGolem.ID, world, position);
golem.animations().playRepeat(Models.GemGolem.Animation.WALK);

// A prop, drawn on the CPU. Set cpu() on it when you build the pack.
ModelEntity sword = new ModelEntity(Models.Weapon.ID, world, position, RenderMode.CPU);
```

Load the pack once, after `MinecraftServer.init()` and before you spawn models.

To load a new pack while the server runs, remove all GPU models first. Otherwise `loadPack` throws
an `IllegalStateException`.

## Send the pack to players

You host the zip files, such as on a web server or a CDN. WSEE sends each player their pack.

### Let players choose their pack

```java
ResourcePackBundle packs = ResourcePackBundle.fromDirectory(Path.of("build/wsee/gpu-pack"))
        .withUris(pack -> URI.create("https://cdn.example.com/" + pack.file().getFileName()));

PackChooser.BlackScreenGate gate = PackChooser.blackScreenGate(
        MinecraftServer.getGlobalEventHandler(),
        lobby,                               // the world players enter
        new Pos(0.5, 40, 0.5),               // where they appear
        PackChooser.PackSender.of(packs),
        player -> player.sendMessage("Welcome!"));   // runs when they enter
MinecraftServer.getCommandManager().register(gate.command());   // adds /pack
```

A server cannot see which graphics card a player has, so WSEE asks. A new player waits on a black
screen with a menu: **NVIDIA / AMD / Intel**, **Apple Silicon** or **CPU mode**, which uses the legacy
pack. A player whose game could not load the shader pack is offered CPU mode. When the pack has
loaded, they enter your world. Players who chose before go straight in.

The gate decides where players spawn when they join, so don't set the spawning instance yourself.
With `/pack` players can choose again. `/pack reset` forgets their choice.

You can change the title of the menu with
`gate.withDialogTitle(Component.text("My server"))`.

### Your own settings screen

```java
gate.withScreen((player, current, reason, chosen) -> {
    Inventory menu = new Inventory(InventoryType.CHEST_1_ROW, Component.text("Your graphics card"));
    menu.setItemStack(3, ItemStack.of(Material.LIME_DYE).withCustomName(Component.text("NVIDIA, AMD or Intel")));
    menu.setItemStack(5, ItemStack.of(Material.WHITE_DYE).withCustomName(Component.text("Mac")));
    menu.eventNode().addListener(InventoryPreClickEvent.class, click -> {
        click.setCancelled(true);
        if (click.getSlot() != 3 && click.getSlot() != 5) return;
        player.closeInventory();
        chosen.accept(current.withGpuEnabled(true)
                .withPackProfile(click.getSlot() == 5 ? ShaderPackProfile.APPLE : ShaderPackProfile.DEFAULT));
    });
    player.openInventory(menu);
});
```

`gate.withScreen` replaces the menu with a screen of your own: a dialog, an inventory, a world with signs or a
web page. A `SettingsScreen` gets the player, their settings so far, the reason it opens and a function that
takes the new settings. WSEE saves them, sends the pack that belongs to them and lets a new player into the
world.

| Reason | When the screen opens |
| --- | --- |
| `JOIN` | The player joins and has no settings yet. They wait on the black screen until you call `chosen`. |
| `COMMAND` | The player typed `/pack`. |
| `LOAD_FAILED` | The player's game could not load the shader pack. Offer CPU mode: `current.withGpuEnabled(false)`. |

`chosen` can be called later and from any thread. `withCustom("key", "value")` saves settings of your own with
the player's choice.

### Remember the choice

```java
ModelEngine.setSettingsStore(new SqlitePlayerSettingsStore(Path.of("data/wsee-settings.db")));
```

Choices are kept in memory until the server stops. This store saves them in a file. It needs `org.xerial:sqlite-jdbc`
in your dependencies.

To use your own database, implement `PlayerSettingsStore`. A world can also have a store of its own:
`ModelEngine.setSettingsStore(world, store)`.

### Send the pack yourself

```java
ResourcePackBundle.PackEntry pack = packs.resolveForPlayer(player);
// pack.uri(), pack.sha1() and pack.file() describe the zip to send.
```

Use this if you have your own join flow. A player who has not chosen gets the Windows and Linux pack. You can open the
menu with `PackChooser.openChooser(player, true)` and react to the answer with `PackChooser.install(...)`. The [API
guide](api.md#packs-and-player-settings) lists the other methods, including how to choose for a player.

## Choose a render mode

```java
// For one model
new ModelEntity(Models.Weapon.ID, world, position, RenderMode.CPU);

// For all models from now on
ModelEngine.setDefaultRenderMode(RenderMode.AUTO);
```

The render mode decides what happens when a model cannot be on the GPU. With a GPU pack loaded, the default is
`GPU_ONLY`.

| Mode | What it does |
| --- | --- |
| `GPU_ONLY` (default) | Draws on the GPU. If that is not possible, it logs the reason and `animations()` throws an `IllegalStateException`. |
| `AUTO` | Draws on the GPU if possible. Otherwise the model uses CPU rendering. |
| `CPU` | Always uses CPU rendering |

Use `AUTO` for models that can exceed the limit, for example mobs that players spawn.

The choice is made when the model gets its animation handler, which is the first call to
`animations()`. A model that never gets one is set up at the end of the tick it was created in.

**A model that starts on the GPU never changes to CPU rendering**, and a model that starts on the CPU
never changes to the GPU.

### When a model is drawn on the CPU

With a GPU pack loaded, CPU rendering is used only in these cases:

- **You asked for it** with `RenderMode.CPU`.
- **The mode is `AUTO` and the model cannot be set up on the GPU.** The reasons are listed under
  [Troubleshooting](#troubleshooting).
- **The mode is `GPU_ONLY`, but you never call `animations()`** and the model cannot be set up. There
  is no call that could throw, so the model is drawn on the CPU. The log tells you why.
- **The player uses the legacy pack.** Only that player sees CPU rendering. Everyone else still sees
  the GPU model.
- **The model is an `EmotePlayer`.** These always use CPU rendering.

Moving a `ModelEntity` to another world sets it up again there, and the same rules apply. In `AUTO` it is drawn on the
CPU if the model has no free GPU slot in the new world. In `GPU_ONLY` the future returned by `setInstance`
fails instead, unless the model never called `animations()`: that one is then drawn on the CPU.

## Choose a tier for each model

You set the tier of each model when you build the pack.

![Render tiers](render-tiers.svg)

| Tier | Good for | Where its shape and texture are stored |
| --- | --- | --- |
| **1. Shader-compiled**, `shader()` | Three or four common enemies, with hundreds on screen | In the shaders of the pack |
| **2. Map texture** (default) | Bosses, NPCs, pets; any number of model types | In the model's own map textures |
| **3. CPU**, `cpu()` | Props that don't move | In ordinary item models |

Use tier 1 only for models seen in large crowds.

**Tier 1 has limited room.** Every model in it makes the shaders larger, and the player's client has to
compile them the first time it loads the pack. Use it for three or four models at most, or one or two
if your players use NVIDIA cards with Minecraft's OpenGL backend. The build warns you when the
shaders get too large.

**Tier 2 has no such limit.** The shaders stay the same size. It is slower in crowds, because the client slows
down with the number of different map textures in view and a large model needs several for each copy.

![Frame rate, packets and data in each render mode](modes.svg)

With 200 large models in view, tier 1 draws three times as many frames as tier 2, and tier 2 1.2 times as many as the
CPU. With 303 small models, tier 1 draws 1.5 times as many as tier 2, and tier 2 1.4 times as many as the CPU. With a
hundred mostly small models, tiers 1 and 2 are nearly the same. The server's time per tick is similar in both.
[Performance](performance.md#large-and-small-models) has the numbers for each mode, including network use and server time.

The build prints a tip when a model in tier 2 may have so many copies that tier 1 would suit it better.

With four or fewer GPU models, and neither `shader()` nor `maxInstances` set on a model, all models are compiled into
the shaders in a simpler layout than tier 1. The benchmarks call this an **inline pack**. Every other pack uses the
tiers above and is called a **map-resident pack**.

## Set the number of GPU slots

```kotlin
wsee {
    models {
        zombie { maxInstances = 200 }
        dragon { maxInstances = 2 }
    }
    maxInstances = 64   // for every other model
}
```

`maxInstances` is the number of GPU slots a model has in one world. Each copy of the model on the GPU needs one slot. The
default is 64. Raise it for enemies that come in crowds and lower it for bosses.

A copy reads its animation from a map. The map IDs of all slots are written into the resource pack when it is built, so
the server can't add slots while the game runs. Every world has its own slots: with 64, there can be 64
golems in the lobby and 64 more in an arena.

When all slots are used:

- In `GPU_ONLY`, `animations()` throws an `IllegalStateException` for the next copy.
- In `AUTO`, the next copy is drawn on the CPU for as long as it lives.

![40 zombies use 40 of 64 GPU slots. Of 160 zombies, 64 have a slot and 96 are drawn on the CPU](buckets.svg)

Removing a model frees its slot for a copy that is spawned later.

The pack contains files for all 64 slots of every model, and each player's game loads all of them, used or not. The build
warns you when they are too many for a client with 2 GB of memory. See
the [measurements](#measurements).

## Keep effects in step with the model

```java
GenericModel model = golem.getModel();

// Where players see the hand now. null if there is no such bone or locator
Point hand = model.getVisualLocator(Models.GemGolem.Bone.HIT_VFX);
if (hand != null) {
    world.sendGroupedPacket(new ParticlePacket(Particle.FLAME, hand, Vec.ZERO, 0f, 1));
}
```

Players see a GPU model **three ticks (150 ms) late**. The delay covers late packets. Sounds and particles from
Blockbench keyframes have the same delay. Effects you spawn yourself need the position on the player's screen, as
above. A locator is a named point you place in Blockbench.

Hitboxes are not delayed: the server works them out for the current tick.

| Method | What it returns |
| --- | --- |
| `getVisualLagTicks()` | The delay in ticks: 3 on the GPU, 0 on the CPU |
| `getVisualLocator(name)` | Where a bone or locator is on screen |
| `getVisualPosition(ticks)` | Where the whole model is on screen |
| `getVisualGlobalRotation(ticks)`, `getVisualPitch(ticks)` | Which way it faces on screen |

The `ticks` argument is for effects that the client smooths by itself, such as a display entity that
moves over one tick. Pass that number of ticks, or `0`. `getVisualLocator(name, ticks)` takes it too.
On the CPU all of these return the current values.

Use `getLocator(name)` for game logic, such as where a projectile starts.

## Run without the GPU

**With the pack you already have.** Call this before you spawn models, and every model uses CPU
rendering. Players can use any of the three packs.

```java
ModelEngine.setDefaultRenderMode(RenderMode.CPU);
```

**Without Python.** You can also build only the ordinary models:

1. Create `src/main/pack/pack.mcmeta`:

   ```json
   {
     "pack": {
       "min_format": 104,
       "max_format": 104,
       "description": "My server"
     }
   }
   ```

2. Add this to `build.gradle.kts`:

   ```kotlin
   wsee {
       packTemplate = layout.projectDirectory.dir("src/main/pack")
   }

   tasks.register<Zip>("cpuPack") {
       dependsOn("wseeCompileModels")
       from(layout.buildDirectory.dir("wsee/assets/resourcepack"))
       destinationDirectory = layout.buildDirectory.dir("wsee/cpu-pack")
       archiveFileName = "resource-pack.zip"
   }
   ```

3. Run `./gradlew cpuPack`. Send `build/wsee/cpu-pack/resource-pack.zip` to players, and load the
   models with `ModelEngine.loadPack(Path.of("build/wsee/assets"))`.

## Before you open your server

- **Make the pack required.** WSEE does not check what a client has loaded. A player
  without it does not see your models properly. `PackSender.of(...)` sends the pack as required.
- **Watch out for other packs with shaders.** This pack replaces Minecraft's `entity`,
  `rendertype_outline` and `text` core shaders. You have to merge other packs that change them by
  hand.
- **Use the right Minecraft version.** The pack is for 26.4.1 only. On another version its shaders fail
  to compile, and the client then drops the whole server pack.
- **Tell players about the first load.** It takes longer than later ones, as described below.

### How long the first load takes

The client compiles the shaders the first time it loads the pack. The graphics driver remembers the
result, so later loads are fast.

With Minecraft's Vulkan backend, the loading screen keeps moving. With the OpenGL backend, the window
freezes until the shaders are ready, and on NVIDIA cards that can take most of a minute, or more than
4 minutes with shader-compiled models. Mention
this in the pack prompt. The [measurements](#measurements)
list times for several graphics cards.

## Troubleshooting

### The model is not on the GPU

Look in the server log. In `GPU_ONLY` the line starts with `GPU rendering failed for model`. In `AUTO` it
says `falls back to CPU rendering`, once for each model and reason. Both end with a link to the fix.

Setup problems are red in the console: a pack that is missing or older than your models, a pack URL that
players can't download from, particle effects without ParticleEmitter, or a `-Dwsee...` setting that doesn't
exist or has an invalid value. The environment variable `NO_COLOR=1` turns the color off.

| The message says | What to do |
| --- | --- |
| `Model is not present in the loaded GPU render pack` | Remove `cpu()` or `exclude()` from the model and rebuild, or spawn it with `RenderMode.CPU`. |
| `No free GPU channel` | All GPU slots of the model are used. Raise `maxInstances` for it and rebuild, or use `AUTO`. |
| `Model scale ... is outside supported GPU pack range` | Build the pack with a `scale` closer to the size you use. |
| `Runtime geometry mismatch` or `Runtime visual bone set does not match` | Rebuild the pack. If your model class changes bones or the pivot, use `RenderMode.CPU`. |
| `no render pack is loaded` | Load `build/wsee/gpu-pack`, not `build/wsee/assets`. |

A channel is what one copy of a model uses on the GPU.

### The model is on the GPU but looks wrong

| What you see | Why |
| --- | --- |
| The normal texture instead of your own [texture state](api.md#change-how-a-model-looks) | GPU models only have the states `normal`, `hit` and `invisible`. Use `RenderMode.CPU` for others. |
| The model holds a pose, then continues | The pose could not be described within the [limits](#limits). Large models reach them first. The reason is logged once. |
| The model disappears when it gets very small | Its scale is below the [limit](#limits). It comes back when it grows. |
| Small cubes, such as eyes and teeth, vanish in the distance | This saves work for the client. Raise it for a boss that players see from afar: `boss.setDetailDistance(64)`. For all models, see [Tuning](#tuning). |
| Models freeze while a player watches through another entity | Use `ModelEngine.spectate(player, camera)` instead of `player.spectate(camera)`. |

### The pack fails to load on the server

- `was built by another version of WSEE`: rebuild the pack.
- `Destroy GPU-rendered models before loading a pack again`: remove all GPU models first.
- `No model '...' in the loaded pack`: check the model ID. It is the path of the file inside the
  models folder, with the extension.

## What works on the GPU

Supported:

- Looping animations, single animations, reverse, pause and blending from one into the next
- Animations that move only some of the bones, and layers, which are animations played on top of another
- Molang expressions, and animations you register while the server runs
- Head rotation, and the position, direction and size of the model
- The hit color and hidden bones
- Glowing, for everyone or for one player

Hitboxes, seats, nametags, locators, attached models, animation callbacks and keyframe effects run on
the server. They work the same with both kinds of rendering.

## Limits

| Limit | Value |
| --- | --- |
| Minecraft version | 26.4.1 only (pack format 104) |
| Kinds of GPU model in one pack | 16,382 |
| GPU slots of one model in each world | 64 by default, 1,024 at most |
| Bones per model | 928. The server may refuse a pack with a larger model. |
| Scale | From 1/256 of the `scale` in the pack to just under 64 times that `scale` |
| Size of one bone | 192 Blockbench units (12 blocks) in each direction in CPU mode. The GPU does not have this limit. |
| Pivot point of a bone | At most 80 units (5 blocks) from the middle of the bone's cubes in CPU mode. The GPU does not have this limit. |
| Height in the world | Y from −2,048 to 2,048 |
| Accuracy | 1/16 block for each corner, 1/64 block for each joint |

## Tuning

```java
// Keep small cubes visible up to 48 blocks away
GpuSettings.setDetailDistance(48);

// No bandwidth limit per model
GpuSettings.setModelBytesPerSecond(0);
```

You can change these settings in code or with a JVM property. A curve describes how the bones move over several ticks,
and the server fits them from your animations.

| Setting | Default | What it does |
| --- | --- | --- |
| `setDetailDistance(blocks)`<br>`-Dwsee.gpu.detailDistance` | 24 | Distance after which a model loses its smallest faces. It is measured from the nearest viewer, or from the camera that viewer watches through (`ModelEngine.spectate`). `0` always draws all of them. |
| `setCullDistance(blocks)`<br>`-Dwsee.gpu.cullDistance` | 8 | Helps clients skip models that are out of view. `0` turns this off. |
| `setModelBytesPerSecond(bytes)`<br>`-Dwsee.gpu.modelBytesPerSecond` | 8000 | Bandwidth for the animation of one model. `0` removes the limit. |
| `setFitBudgetMicros(micros)`<br>`-Dwsee.gpu.fitBudgetMicros` | 12000 | Server time per tick for preparing animations. `0` removes the limit. |
| `setCurveCacheSize(curves)`<br>`-Dwsee.gpu.curveCacheSize` | 4096 | Fitted curves kept for reuse. Raise it (for example to 32768) if server ticks are long in scenes that repeat; mind the memory: there are two caches of this size, and a curve of a model with some twenty bones takes about 25 KB, so 32768 can grow to about 1.6 GB (the default to about 200 MB). |
| `-Dwsee.gpu.poseThreads` | 1 | Threads that work out poses and curves at the end of a tick, the tick thread included. `4` helps when many models are in view. The accuracy is the same. |

**Detail distance.** Beyond this distance a model is drawn without the faces that make up the last 3%
of its surface. Beyond twice the distance it is 10%, and beyond three times 30%. The distance grows
with the scale of the model. The nearest player decides for everyone.

**Cull distance.** This is how far a model may move before the box that clients use to skip it is
placed again. A smaller value lets clients skip models sooner, but sends a little more data for fast
ones. Values other than `0` are kept between 2 and 24.

**Bytes per second.** Fast, detailed motion that would need more is sent in longer pieces that are
slightly less exact.

**Fit budget.** The time is shared by all models. A model that has to wait sends plain poses for that
tick and is prepared later.

**Curves kept between runs.** The server writes the curves it has fitted to a file beside the pack folder, `<pack
folder>-curves.bin`, every 30 seconds and when it stops. The next start reads it. The file holds up to 64 MB. It is
only used by the exact build of WSEE that wrote it; another build starts a new one and says so in the log. You can
delete it at any time. Without a fit budget (`0`) there is no file.

To fill the file before players come, run your scenes once with `-Dwsee.gpu.fillCurves=true
-Dwsee.gpu.fitBudgetMicros=0`, then copy it to the server. Ticks are long in such a run.

Setting a head rotation or another input every tick costs more, because WSEE cannot predict the
motion and has to send it tick by tick.

Models of the same kind share their prepared animations. The cache holds
131,072 curves and 6,000,000 frames (about 300 MB at most). If your models have
more animation than that, raise `-Dwsee.frameCache.curves` and `-Dwsee.frameCache.frames`.

## Build without the Gradle plugin

The plugin runs Python scripts from the `tools` folder of this repository. To run them yourself, clone
the repository and install the Python packages:

```shell
pip install -r tools/requirements.txt
```

Take Minecraft's shaders out of the 26.4.1 client. You only do this once:

```shell
python3 tools/extract_vanilla_shaders.py --jar /path/to/26.4.1.jar
```

Then build the pack:

```shell
python3 tools/build_gpu_pack.py \
  --assets src/test/resources \
  --out build/gpu-pack \
  --model gem_golem.bbmodel \
  --model ticktick.bbmodel \
  --cpu-model weapon.bbmodel \
  --shader-model gem_golem.bbmodel \
  --max-instances gem_golem.bbmodel=200
```

`--assets` is a folder with compiled models: `model_mappings.json`, `models/` and `resourcepack/`.
`./gradlew buildDemoPack` creates one for the demo models, and
[`PackBuilder`](api.md#compile-models-yourself) creates one for your own.

Each `wsee` option has a matching flag. `python3 tools/build_gpu_pack.py --help` lists them all.

To check the finished shaders without starting the game, install the glslang and SPIRV-Tools packages
and run:

```shell
python3 tools/check_shaders_26_4.py build/gpu-pack/resource-pack.zip
```

## Measurements

See [Choose a tier](#choose-a-tier-for-each-model) for what inline and map-resident mean. RSS is the memory the
whole client uses.

- **Tier 1 is limited.** Every shader-compiled model makes the shaders larger, and the client
  compiles them when it first loads the pack. Three or four models is the intended size. A
  pack with three (a 104-bone dragon, a golem and a small mob) loads in 6 s on an RTX 5060 Ti
  and 25–28 s on an Arc A380; it did not finish loading within 4 minutes on NVIDIA's OpenGL
  backend, so keep tier 1 to one or two models if your players use it. The build warns when
  the list gets large.
- **Tier 2 has no model limit.** The shaders stay the same size whatever the number of models,
  and a 200-model pack loads in 2 to 6 s. The cost is in crowds: the client slows down with
  the number of different map textures in view, and a large model needs several per instance.
  With 200 instances of a 104-bone model in view an RTX 5070 drew 33 fps in tier 2 and
  107 fps in tier 1; with 1,003 models, 5 fps and 34 fps.
- **First load.** The client compiles the shaders when it first loads the pack
  ([numbers](performance.md)): 2.0–5.5 s for a 200-model map-resident pack across Vulkan and
  Metal GPUs (2.05 s RTX 5070, 2.40 s RTX 5060 Ti, 2.70 s Apple M5 Pro, 4.95 s Arc A380,
  5.45 s Radeon 890M); 2–6 s for a four-model inline pack. On the Vulkan backend the
  loading screen stays alive; on the OpenGL backend the window freezes until it is done (3–10 s
  on Mesa, 33–54 s on NVIDIA for the 200-model map-resident pack). Drivers cache the result, so
  later loads are fast.
- **OpenGL backend: inline packs can fail on NVIDIA.** NVIDIA's OpenGL compiler has room for
  about 4,096 table entries per shader. An 11-model inline pack (6,150 entries in the vertex
  shader) fails to link there, and the client then discards the whole server pack. A
  map-resident pack loads there. The Vulkan backend is not affected.
- **Slots cost memory.** Every slot is an entry in the pack's item definitions, and the client loads all of them.
  200 models on an RTX 5070 with a 2 GB client heap (`-Xmx2G`):

  | `maxInstances` | First load | Client memory |
  | --- | --- | --- |
  | 32 | 2.5 s | 2.4 GB |
  | 64 (default) | 2.6 s | 2.9 GB |

  With 256 slots for each model (51,200 in all) the client needs more than a 2 GB heap: 7.3 s and 5.4 GB on an RTX 5060 Ti. The
  builder prints a warning above 100,000 carrier pieces (the parts of the items that stand for models on the GPU), which is about 200 models with 64 slots each.
- **Pack size:** a pack of four models is **~379 KB** with 32 slots for each and **~498 KB** with 256. Its first load takes
  **2-6 s** on NVIDIA, AMD, Intel and Apple Silicon.

## Tested hardware

WSEE's GPU rendering has been checked in game with the unmodified Minecraft 26.4 client on:

| System | Graphics |
| --- | --- |
| Linux, Vulkan | NVIDIA RTX 5070 and RTX 5060 Ti 16 GB; AMD Radeon 890M and Ryzen 7 9800X3D iGPU (Mesa RADV); Intel Arc A380 (Mesa ANV) |
| Linux, OpenGL | AMD Radeon 890M and Intel Arc A380 (Mesa); NVIDIA RTX 5070 and RTX 5060 Ti, with map-resident packs |
| macOS, Metal | Apple M5 Pro, with `resource-pack-apple.zip` |

On the Mac, the Apple pack compiles in 2 s the first time and runs 30×–85× faster than the default
pack.

WSEE has not been measured on Windows. Windows players use the same `resource-pack.zip` as Linux
players.

See [Performance](performance.md) for frame rates, server tick times and network use.

## How it works inside

Terms:

- A **carrier** is the one display entity that stands for a model on the GPU. The model is drawn from
  the vertices of its item.
- A **channel** is what one copy uses on the GPU: a carrier item and its share of a map texture.
- A **curve** describes how the bones move over several ticks.

```text
Build time   .bbmodel ──► cubes, UVs and textures: in the shaders (tier 1) or in map data (tier 2)
                      ──► one carrier item per channel, bound to a vanilla map ID

Every few    AnimationHandler ──► fit bone curves for the next ticks (up to 8) and predict
ticks                             where the model will be, write both into a 128×128 map

Each tick    check that nothing changed ──► usually send nothing; every 5th tick, the clock target

Each frame   vertex shader ──► read the curves and positions from the map texture
                           ──► evaluate every bone and its parent chain for each vertex
```

- **No client mod.** The data channel is an ordinary vanilla map texture, the clock is vanilla
  display interpolation, and the shaders come from the resource pack.
- **Joints stay connected** because bones are composed parent-to-child on the client every
  frame, where separately interpolated display entities drift apart.
- **The clock is driven by the server.** It advances through data the server sent, not by the
  client's own game time, so a stalled server cannot make a model run ahead of its hitboxes.
- **Curves and positions are sent ahead of time.** They are replaced only when something
  changes: a new clip, a blend, a procedural input, a change of direction. Because playback runs
  three ticks behind, the replacement always arrives before the client reaches the tick it
  changes. A model that is not animating and not moving sends nothing.
- **The client's cost is mostly vanilla's.** Minecraft rebuilds a map's whole texture whenever
  its data changes and submits every visible model's vertices each frame; the shader is not the
  limit. Sending ahead keeps map changes rare: each change carries up to six curves (the one
  about to play and up to five after it) and the root positions for the next 34 ticks. Positions are
  predicted from the last few ticks' steps on each axis, which follows a straight line, an
  acceleration, a circle or a bob alike; a model that has
  nearly travelled far enough to move its carrier moves it with the next curve, and a far
  model's predicted positions may stray further from the real ones before they are corrected
  (1 cm at 32 blocks from its nearest viewer, less when closer and more when farther away). A correction
  also covers the ticks that have not been played yet, so it does not show. Level of detail and
  culling cut the vertices.
  The carrier holds only the faces that can show (a flat plane's empty sides are left out),
  largest first; a glowing model switches to a carrier of whole cubes, which its outline needs.
- **Culling uses vanilla's own box.** The carrier entity stays pinned while the shader moves
  the model, so the carrier is placed below the model with a culling box that covers everywhere
  the model can go before the carrier is placed again. The carrier never leaves the model's
  own 16-block chunk section, because clients skip entities in sections buried in solid ground.
- **Identical models share work.** Models of one type in the same animation phase use one
  fitted curve, computed once.
- **A model without viewers restarts its animation stream** when somebody sees it again. The stream
  also restarts when its counters run out, after 14 to 29 hours without a break. The model then holds
  its pose for about a quarter of a second.
- **Late data.** Playback stays exact when a viewer's data arrives up to 3 ticks (150 ms) later than
  usual. Beyond that, a model keeps playing what it last received and corrects itself when the data
  arrives. If nothing arrives any more, it holds its last pose, 3 to 7 ticks (150 to 350 ms) after
  the last packet. The game cannot tell a lost packet from a stalled server, so in both cases a model
  runs on by up to 5 ticks. A mob that changes direction right after a stall jumps back to its new path.
- **Slow servers.** Below 20 ticks per second, models play evenly at the server's speed.
- **Loading in two steps.** `ModelEngine.loadPack` calls `loadMappings` and then `loadRenderPack`. Use
  the same order if you call them yourself, because loading mappings clears the render pack. Take the
  mappings from the GPU pack, not from `build/wsee/assets`: the item numbers are different.
