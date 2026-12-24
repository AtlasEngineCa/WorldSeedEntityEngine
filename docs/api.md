# API guide

[README](../README.md) · [GPU animation](gpu-animation.md) · [Performance](performance.md)

This is the guide to the Java API. You need Java 25 and Minestom for Minecraft 26.4.1 to use WSEE `14.0.4`. If
you have not spawned a model yet, start with the [quick start](../README.md#quick-start).

A bone is a group of cubes in Blockbench that an animation moves. In the examples, `world` is a
Minestom `Instance`, `position` is a `Pos` and `golem` is a `ModelEntity`.

## Load your models

```java
ModelEngine.loadPack(Path.of("build/wsee/gpu-pack"));
```

Load your pack once, after `MinecraftServer.init()` and before you spawn a model. `./gradlew wseeGpuPack` builds this
folder. See [Build the pack](gpu-animation.md#build-the-pack).

## Spawn a model

```java
ModelEntity golem = new ModelEntity(Models.GemGolem.ID, world, position);
```

`Models` is [generated from your files](#use-names-from-your-models-safely). A model ID is a string, the path of the
file in the models folder: `"mobs/boss.bbmodel"`.

`ModelEntity` is a Minestom `EntityCreature`. The model follows the entity, is shown to the same players, and
disappears when you call `golem.remove()`. The entity itself is invisible.

You can also set the size, the entity type and the [render mode](gpu-animation.md#choose-a-render-mode):

```java
// The size of the model. 1.5f makes it 1.5 times as large.
new ModelEntity(Models.GemGolem.ID, world, position, 1.5f);

// The type of the invisible entity. It sets the entity's own hitbox and attributes, such as health.
// Without it, the type is ZOMBIE.
new ModelEntity(EntityType.IRON_GOLEM, Models.GemGolem.ID, world, position);

// What draws the model. CPU makes one entity per bone, and suits props that don't move.
// Without it, a model in your GPU pack is drawn by the player's graphics card, as one entity.
new ModelEntity(Models.Chest.ID, world, position, RenderMode.CPU);
```

Extend `ModelEntity` to give a mob its own behavior:

```java
public class GemGolem extends ModelEntity {
    public GemGolem(Instance world, Pos position) {
        super(Models.GemGolem.ID, world, position);
        animations().playRepeat(Models.GemGolem.Animation.WALK);
    }
}
```

### Turn smoothly

```java
// Turn at most 20 degrees per tick, so half a turn takes 9 ticks
golem.setTurnSpeed(20);

// The same for every ModelEntity created from now on
ModelEntity.setDefaultTurnSpeed(20);
```

Without a turn speed, the model faces a new direction at once. `0` turns it off again. You can also set the default with
`-Dwsee.turnSpeed=20`. Only the model turns slowly. The entity's own view still changes at once, and so does the first
direction you give it.

## Play animations

```java
AnimationHandler animations = golem.animations();

// Loop an animation until another one replaces it
animations.playRepeat(Models.GemGolem.Animation.WALK);

// Play an animation once, then go back to walking
animations.playOnce(Models.GemGolem.Animation.ATTACK);

// Play an animation once, then run your code
animations.playOnce(Models.GemGolem.Animation.DEATH, golem::remove);
```

**`playRepeat` only loops an animation whose loop mode is set to loop in Blockbench.**

You can call `playRepeat` while a `playOnce` animation is running, for example when a mob starts to walk
in the middle of an attack. The attack finishes, and the model then goes on with the new animation.

### Blend between animations

```java
// Change from the current pose to walking over 6 ticks
animations.playRepeat(Models.GemGolem.Animation.WALK, 6);

// Change to the attack over 6 ticks, and back to walking during its last 6 ticks.
// null: no code to run at the end
animations.playOnce(Models.GemGolem.Animation.ATTACK, 6, null);

// End the attack now, and change back to walking over 6 ticks
animations.stopOnce(6);
```

A blend moves smoothly from one pose to the next. The number is how many ticks that takes. `0` changes the pose without
a blend.

### Move only part of the body

```java
// false: move only the bones that the attack uses
animations.playOnce(Models.GemGolem.Animation.ATTACK, false, null);
```

`playOnce` normally takes over the whole model. With `false` the legs keep walking, because the attack doesn't move them.

### Play two animations at once

```java
animations.playRepeat(Models.GemGolem.Animation.WALK);

// Play an attack on top of the walk, in a layer called "arms"
animations.playLayer("arms", Models.GemGolem.Animation.ATTACK_NEAR);
```

A layer is a second animation that plays at the same time as the first one. Bones that the second animation uses follow
it, and all others keep playing the first. Here one arm hits while the legs keep walking.

`"arms"` is a name you make up. Playing another animation in the layer `"arms"` replaces this one. An animation in a
layer with another name plays at the same time.

**Stop a layer.** The layer ends when its animation does. If the animation loops or holds its last frame, stop it
yourself:

```java
// End the layer, and change back to the first animation over 5 ticks
animations.stopLayer("arms", 5);
```

**Choose the bones of a layer.** This attack moves both arms and the body. `boneMask` is the list of bones that the layer
may move, so here it moves only the arms, and the body keeps walking:

```java
animations.playLayer("arms", Models.GemGolem.Animation.ATTACK, LayerOptions.builder()
        .boneMask(Models.GemGolem.Bone.ARM_LEFT, Models.GemGolem.Bone.ARM_RIGHT)
        .build());
```

**Fade a layer in, or make it weaker:**

```java
animations.playLayer("arms", Models.GemGolem.Animation.ATTACK_NEAR, LayerOptions.builder()
        // Change to the layer's pose over 5 ticks
        .transitionTicks(5)
        // Go only half of the way to the layer's pose. 1 is the default.
        .weight(0.5)
        .build());
```

**Add a movement to the current pose.** An additive layer adds its movement to the pose the model already has, instead of
replacing it, such as flinching from a hit while walking. Here `guard` is a Boneguard from the demo:

```java
guard.animations().playLayer("hit", Models.Boneguard.Animation.HIT, LayerOptions.builder()
        .additive(true)
        .build());
```

### Act at the right moment

```java
animations.playOnce(Models.GemGolem.Animation.ATTACK);

// Run code at the tick of every marker called "hit"
for (AnimationMarker marker : animations.getAnimation(Models.GemGolem.Animation.ATTACK).getMarkers()) {
    if (marker.name().equals("hit")) {
        golem.scheduler().buildTask(() -> { /* deal damage */ })
                .delay(TaskSchedule.tick(marker.tick()))
                .schedule();
    }
}
```

A marker is an instruction you put on the timeline in Blockbench. Use it to time things like damage. This one is called
`hit`. You can also [run code when the animation reaches a keyframe](#run-your-own-code-at-a-keyframe).

### Control animations with variables

```java
golem.getModel().setMolangVariable("speed", 0.5);
```

Molang is the small expression language you can type into Blockbench keyframes. There, this variable is
`variable.speed` or `v.speed`.

In an animation without a length, `query.anim_time` goes back 1,440 seconds after 27 minutes. A sine whose speed is a
multiple of 0.25 degrees per second continues without a jump.

## Sounds and particles

Sound and particle keyframes from Blockbench play in step with the model.

### Sounds

Put `.ogg` files anywhere in your models folder, or save them inside the Blockbench project.
They become part of the pack. A keyframe can also name a Minecraft sound.

### Particles

Custom particles are made in [Snowstorm](https://snowstorm.app), a particle editor, and can be drawn on the player's GPU.
They need the
[ParticleEmitter](https://reposilite.atlasengine.ca/#/public/net/worldseed/particleemitter/ParticleEmitter)
library:

```kotlin
dependencies {
    implementation("net.worldseed.particleemitter:ParticleEmitter:2.1.0")
}
```

Minecraft's own particles work without it.

Put the `.particle.json` files in your models folder. `loadPack` then loads them with the models.
A particle keyframe names the file (or the effect's identifier) and the locator it comes from. The effect
is drawn at the model's scale, starts when players see that moment of the animation, and stops when the
model is removed.

### Draw particles on the GPU

The effect needs a [`gpu` section](https://github.com/AtlasEngineCa/ParticleEmitter/blob/master/docs/gpu-particles.md). A whole burst
is one entity. To use it on a model:

1. Build a `GpuParticleAtlas` from your effects.
2. Call `writeResourcePack` with your [`packTemplate`](gpu-animation.md#options) folder.
3. Save the manifest with `saveManifest` as `gpu_atlas.json` in your models folder, next to the effects.
4. Run `./gradlew wseeGpuPack`. It adds the particles to the pack's text shader.

The burst starts at the keyframe's locator. The floor is the height of the model's own position.

Players in CPU mode get the effect simulated from its `components`, one entity for each particle. An effect with
empty `components` shows them nothing.

With your own runtime (`setParticleEffects`), set who has the pack:

```java
fx.setGpuViewers(player -> ModelEngine.getPlayerSettings(player).gpuEnabled());
```

### Particles without a `gpu` section

To draw them with your own sprites, build a `ParticleFontAtlas`, write its resource
pack files into your pack with `writeResourcePack`, and save its manifest as `particle_atlas.json` in your models folder.
Set `"minestom": {"particle": "text_display"}` in the effect's `description`. Every sprite is an entity on the client, so
in a crowd use an [effect handler](#run-your-own-code-at-a-keyframe) to leave some effects out.

### Run your own code at a keyframe

```java
golem.animations().setEffectHandler((model, effect) -> {
    if (effect.type() == AnimationEffect.Type.TIMELINE) {
        // The text of the instruction
        System.out.println("Instruction: " + effect.script());
    } else {
        // Play sounds and particles as usual
        AnimationHandler.DEFAULT_EFFECT_HANDLER.onEffect(model, effect);
    }
});
```

A timeline keyframe in Blockbench holds an instruction: a text that you choose. WSEE gives it to your effect handler. The
handler also gets the sound and particle keyframes.

It runs as soon as the server reaches the keyframe. On the GPU, players see that moment `model.getVisualLagTicks()` ticks
later. The default handler waits that long. `setEffectHandler(null)` turns all effects off.

## Use names from your models safely

```java
import wsee.Models;

ModelEntity golem = new ModelEntity(Models.GemGolem.ID, world, position);
golem.animations().playRepeat(Models.GemGolem.Animation.WALK);           // "walk"
golem.getModel().setBoneVisible(Models.GemGolem.Bone.ARM_LEFT, false);   // "arm_left"
golem.getModel().setState(Models.GemGolem.State.HIT);                    // "hit"

Models.GemGolem.Animation.values();   // every animation of this model
Models.ids();                         // every model ID
```

The Gradle plugin creates this class with the names in your `.bbmodel` files. If someone renames an
animation in Blockbench, the old name becomes a compile error. The constants are strings.

- `gem_golem.bbmodel` becomes `Models.GemGolem`, and `idleExtended` becomes `IDLE_EXTENDED`.
- Two files with the same name in different folders get the folder in front:
  `mobs/boss.bbmodel` becomes `Models.MobsBoss`.
- To change the package or class name, set `constantsPackage` and `constantsClass` in the `wsee { }`
  block.

## Name your bones

Some bone names have a special job:

| Bone name in Blockbench | What it does |
| --- | --- |
| Contains `hitbox` | Players can [hit and click](#hits-and-clicks) it. It is not drawn. |
| Contains `seat` | Players can [sit](#seats) on it |
| Contains `vfx`, or a Blockbench locator | Marks a [point on the model](#find-a-point-on-a-model), for example for effects |
| Exactly `nametag` or `tag_name` | Holds a [nametag](#nametags) |
| Exactly `head` | Can be [turned by your code](#change-how-a-model-looks) |
| Anything else | An ordinary visible bone |

Upper and lower case matter. Apart from that, models, bones and textures can have any name, with
spaces and accents too. Use the name in Java exactly as it is in Blockbench. The
[wiki](https://github.com/AtlasEngineCa/WorldSeedEntityEngine/wiki/Bone-Types) shows how to set up each
kind.

## Events

| What happens | What you listen to | Where |
| --- | --- | --- |
| A player hits the model | [`EntityAttackEvent`](#hits-and-clicks) | Global event handler |
| A player right-clicks the model | [`PlayerEntityInteractEvent`](#hits-and-clicks) | Global event handler |
| A `playOnce` animation ends | [`AnimationCompleteEvent`](#when-an-animation-ends), or the code you pass to `playOnce` | `model.eventNode()` |
| A rider presses or releases a key | [`ModelControlEvent`](#riders) | `model.eventNode()` |
| A rider presses shift | [`ModelDismountEvent`](#riders) | `model.eventNode()` |
| An animation reaches a sound, particle or timeline keyframe | [The effect handler](#run-your-own-code-at-a-keyframe) | `animations.setEffectHandler(...)` |

`model.eventNode()` gets the events of one model. To get those of all models, listen on the global event handler,
`MinecraftServer.getGlobalEventHandler()`, and ask the event for its `model()`.

### Hits and clicks

```java
GlobalEventHandler events = MinecraftServer.getGlobalEventHandler();

// A player hits a hitbox bone of the golem
events.addListener(EntityAttackEvent.class, event -> {
    if (event.getTarget() == golem && event.getEntity() instanceof Player player) {
        golem.damage(Damage.fromPlayer(player, 4));
    }
});

// A player right-clicks a hitbox bone of the golem
events.addListener(PlayerEntityInteractEvent.class, event -> {
    if (event.getTarget() == golem) event.getPlayer().sendMessage("You clicked the golem");
});
```

These are Minestom's own events, and the target is the `ModelEntity`. Always check the target, because Minestom also
sends one event for the hitbox itself.

Hitboxes follow the animation on the server. On the GPU, players see the model
[three ticks later](gpu-animation.md#keep-effects-in-step-with-the-model).

### When an animation ends

```java
// This one attack has ended
golem.animations().playOnce(Models.GemGolem.Animation.ATTACK, () -> { /* your code */ });

// Any playOnce animation of the golem has ended
golem.getModel().eventNode().addListener(AnimationCompleteEvent.class, event -> {
    if (event.animation().equals(Models.GemGolem.Animation.DEATH)) golem.remove();
});
```

`stopOnce` ends an animation early, and both run then too. An animation that holds its last frame counts as ended when it
reaches that frame.

### Riders

```java
GenericModel model = golem.getModel();

// The rider presses or releases a movement key
model.eventNode().addListener(ModelControlEvent.class, event -> {
    if (event.packet().forward()) { /* move the golem */ }
});

// The rider presses shift
model.eventNode().addListener(ModelDismountEvent.class,
        event -> event.model().dismountEntity(Models.GemGolem.Bone.SEAT, event.rider()));
```

A rider is a player on a [seat](#seats). Shift does nothing until you call `dismountEntity`.

## Change how a model looks

```java
GenericModel model = golem.getModel();

// The red color of a hit, then back to normal
model.setState(Models.GemGolem.State.HIT);
model.setState(Models.GemGolem.State.NORMAL);
```

A state is a set of textures. Every model has the states `normal` and `hit`.

```java
// Hide a bone
model.setBoneVisible(Models.GemGolem.Bone.ARM_LEFT, false);

// Draw an outline, for everyone or for one player
model.setGlowing(NamedTextColor.GOLD);
model.setGlowing(player, NamedTextColor.RED);

// Double the size
model.setGlobalScale(2f);

// Light from blocks and from the sky, 0 to 15. This one gets darker at night.
model.setBrightness(0, 15);

// Or the light of the world around it
model.useWorldLight();

// The same, but never darker than block light 6
model.useWorldLight(6);

// Turn the head 30 degrees, on top of the animation. The model needs a bone called "head".
tuffGolem.getModel().setHeadRotation(Models.TuffGolem.Bone.HEAD, 30);
```

A model is fully lit (15, 15) until you change it. `useWorldLight()` takes the light at the model's position for the
whole model, so a large model turns dark when its position is in a dark place. The world needs `LightingChunk`.
`useWorldLight(int)` sets the least light from blocks, so the model can still be seen at night and in caves.
Attached models keep their own brightness.

### Add your own textures

`tuff_golem.bbmodel.states`, next to `tuff_golem.bbmodel`:

```json
{
  "inactive": {
    "head": "tuff_golem_eyes_closed.png"
  }
}
```

This file adds the state `inactive`. `model.setState(Models.TuffGolem.State.INACTIVE)` then puts the texture
`tuff_golem_eyes_closed.png` on the bone `head`. The texture has to be part of the Blockbench project.

Your own states only work with `RenderMode.CPU`. A model on the GPU shows its normal texture instead.

## Seats

```java
golem.getModel().mountEntity(Models.GemGolem.Bone.SEAT, player);
```

A bone with `seat` in its name carries a player. To steer the model or let the player get off, listen for the keys of the
[rider](#riders).

```java
// The seat keeps the direction it faces now when the model turns
if (golem.getModel().getPart(Models.GemGolem.Bone.SEAT) instanceof RideableBone seat) {
    seat.setFollowModelRotation(false);
}
```

A seat turns with the model by default.

## Nametags

```java
Entity tag = golem.getModel().setNametag(Models.GemGolem.Bone.NAMETAG, Component.text("Gem Golem"));
```

A bone called `nametag` holds text above the model. This creates a text display, which you can change further.
`bindNametag(Models.GemGolem.Bone.NAMETAG, entity)` attaches an entity of your own instead, and
`unbindNametag(Models.GemGolem.Bone.NAMETAG)` lets it go.

## Find a point on a model

```java
GenericModel model = golem.getModel();

// Where the hand is on the server, for game logic
Point hand = model.getLocator(Models.GemGolem.Bone.HIT_VFX);

// Where players see the hand, for effects you spawn
Point handOnScreen = model.getVisualLocator(Models.GemGolem.Bone.HIT_VFX);
```

A locator is a named point you place in Blockbench. Both methods return where a locator or bone is in the world, or
`null` if it does not exist.

Players see GPU models three ticks late, and `getVisualLocator` accounts for that:
[Keep effects in step with the model](gpu-animation.md#keep-effects-in-step-with-the-model).

To put one model on a bone of another, use `model.attachModel(otherModel, Models.GemGolem.Bone.ARM_RIGHT)`.

## Player emotes

`EmotePlayer` shows a player skin as a model. It walks, looks around, swings its arms and holds items like
a normal player, and it can play your own animations.

```java
PlayerSkin skin = PlayerSkin.fromUsername("Notch");
EmotePlayer actor = new EmotePlayer(world, position, skin);

actor.setItemInMainHand(ItemStack.of(Material.DIAMOND_SWORD));
actor.swingMainHand();

String json = Files.readString(Path.of("emotes/wave.animation.json"));
actor.loadEmotes(ModelLoader.parseAnimations(json));
actor.animations().playOnce("wave");
```

- The animations use the bones `Head`, `Body`, `RightArm`, `LeftArm`, `RightLeg` and `LeftLeg`.
- `actor.setVanillaAnimationsEnabled(false)` stops the walking and looking around, so your animation
  controls the whole body.
- `actor.vanillaAnimationState()` has further poses, such as crouching or holding a bow. Call
  `actor.applyVanillaAnimationState()` to show a change at once.
- An `EmotePlayer` cannot be hurt, and it always uses CPU rendering.

## Use a model without an entity

```java
GenericModel statue = GenericModel.of(Models.GemGolem.ID);

// Optional. Set it before init.
statue.setRenderMode(RenderMode.CPU);

// 1.0f is the size
statue.init(world, position, 1.0f);

// Nobody sees the model until you add them
statue.addViewer(player);

// Only for a model that plays animations
AnimationHandler animations = new AnimationHandlerImpl(statue);
animations.playRepeat(Models.GemGolem.Animation.WALK);

statue.setPosition(position.add(0, 1, 0));
statue.destroy();
```

A `GenericModel` works without a `ModelEntity`, such as for scenery. Create the animation handler after `init`, and
only one per model. To receive hits, connect the model to an entity with `statue.setOwner(entity)`.

To give bones your own behavior, extend `GenericModelImpl` and override `registerBoneSuppliers()`. Such a
model needs `RenderMode.CPU`.

## What happens when a model is removed

- Removing a `ModelEntity`, or any entity you set with `setOwner`, destroys its model.
- Unregistering a world destroys all models in it.
- Destroying a model also stops its animations and destroys the models attached to it. Call `detachModel`
  first for those you want to keep.
- Calling `destroy()` twice is safe.

## Cutscene cameras

```java
ModelEngine.spectate(player, camera);

// Call this before you remove the camera
ModelEngine.stopSpectating(player);
```

Use these instead of `player.spectate(...)` to let a player watch through another entity. With
Minestom's own method, GPU models can freeze on the player's screen.

## Packs and player settings

Package `ca.atlasengine.multipart.pack`. The guide
[Send the pack to players](gpu-animation.md#send-the-pack-to-players) shows how to use these classes.

| Class | What it is |
| --- | --- |
| `ResourcePackBundle` | The pack files. `resolve(settings)` returns the one for a player. |
| `PackChooser` | The menu that asks players for their graphics card, and the `/pack` command |
| `PackChooser.BlackScreenGate` | Holds new players on a black screen until their pack has loaded |
| `SettingsScreen` | A screen of your own in place of the menu. See [Your own settings screen](gpu-animation.md#your-own-settings-screen). |
| `PlayerRenderSettings` | The choice of one player. It cannot be changed; `with...` methods return a copy. |
| `ShaderPackProfile` | `DEFAULT` for Windows and Linux, or `APPLE` |
| `PlayerSettingsStore` | Saves the choices. `InMemoryPlayerSettingsStore` is the default, and `SqlitePlayerSettingsStore` writes to a file. |

You can override a player's choice without changing what is saved:

```java
// The Mac pack for this player.
ModelEngine.overridePlayerSettings(playerId, PlayerRenderSettings.of(ShaderPackProfile.APPLE));
ModelEngine.clearPlayerSettingsOverride(playerId);

// The legacy pack: no shaders, and models drawn on the CPU for this player only.
ModelEngine.overridePlayerSettings(playerId, PlayerRenderSettings.defaults().withGpuEnabled(false));

// Your own rule for everyone.
ModelEngine.setSettingsOverrideResolver((player, saved) -> saved);
```

The menu for new players does not appear for a player with an override.

## Compile models yourself

```java
Path out = Path.of("build/models");
PackBuilder.ConfigJson config = PackBuilder.generate(
        Path.of("bbmodels"),            // your .bbmodel files
        out.resolve("resourcepack"),    // files for the client
        out.resolve("models"));         // files for the server
Files.writeString(out.resolve("model_mappings.json"), config.modelMappings());

ModelEngine.loadPack(out);
```

The Gradle plugin runs `PackBuilder`, which can also be called directly. It reads Blockbench formats 4.x and
5.x.

This gives you models with CPU rendering. The client files still need a `pack.mcmeta` before you can send
them ([example](gpu-animation.md#run-without-the-gpu)). For a GPU pack, continue with
[Build without the Gradle plugin](gpu-animation.md#build-without-the-gradle-plugin).

## Threads

```java
// From another thread, such as after a database call: run the code in the golem's next tick
golem.scheduler().scheduleNextTick(() -> golem.animations().playOnce(Models.GemGolem.Animation.ATTACK));
```

Use a model only from the thread that ticks its world. That thread goes through the model's bones and animations every
tick, without locks. A change from another thread at the same moment can throw a `ConcurrentModificationException` or
show a wrong pose.

Code in event listeners and scheduled tasks already runs on that thread with Minestom's default of one tick thread
(`minestom.dispatcher-threads=1`). Models in different worlds can share a pack even if you use more threads.

## `ModelEngine`

Package `ca.atlasengine.multipart`. All methods are static.

| Method | What it does |
| --- | --- |
| `loadPack(Path)` | Loads everything from one folder: a GPU pack, or compiled models without one |
| `loadMappings(Path, Path)` | Loads `model_mappings.json` and the models folder. Clears the GPU pack. |
| `loadRenderPack(Path)` | Loads `render-pack.json`. Call it after `loadMappings`. |
| `clearRenderPack()` | New models no longer use the GPU. Existing ones stay as they are. |
| `setDefaultRenderMode(RenderMode)` | The [render mode](gpu-animation.md#choose-a-render-mode) of new models |
| `getPackBundle()`, `setPackBundle(...)` | The current pack files. `loadPack` sets them for a GPU pack. |
| `setSettingsStore(...)`, `getPlayerSettings(Player)` | See [Packs and player settings](#packs-and-player-settings) |
| `loadParticles(Path)` | Loads a folder of [`.particle.json` files](#sounds-and-particles) if ParticleEmitter is installed |
| `setParticleEffects(...)`, `getParticleEffects()` | Shares your own ParticleEmitter runtime with WSEE |
| `setSoundNamespace(String)` | The namespace of your sounds in the pack. Default `worldseed`. |
| `setModelMaterial(Material)` | The item that shows CPU models. Default `MAGMA_CREAM`. |
| `getItems(String model, String bone)` | The items of a bone, by state |
| `getOffsetMappings()`, `getDiffMappings()` | Read-only bone offsets, by `"<model>/<bone>"` |
| `getGeoPath(String)`, `getAnimationPath(String)` | The compiled files of a model |

## `ModelEntity`

Package `ca.atlasengine.multipart`. The entity type is `ZOMBIE` where you don't pass one, and the scale is 1.

- `ModelEntity(String modelId, Instance, Pos)`
- `ModelEntity(String modelId, Instance, Pos, float scale)`
- `ModelEntity(String modelId, Instance, Pos, RenderMode)`
- `ModelEntity(EntityType, String modelId, Instance, Pos)`
- `ModelEntity(EntityType, String modelId, Instance, Pos, float scale)`
- `ModelEntity(EntityType, String modelId, Instance, Pos, float scale, RenderMode)`
- `ModelEntity(EntityType, GenericModel, Instance, Pos)`
- `ModelEntity(EntityType, GenericModel, Instance, Pos, float scale)`

| Method | What it does |
| --- | --- |
| `animations()` | The animation handler, created on the first call |
| `getModel()` | The `GenericModel` |
| `setTurnSpeed(double)`, `getTurnSpeed()` | [Smooth turning](#turn-smoothly) |

## `GenericModel`

Package `ca.atlasengine.multipart`.

| For | Methods |
| --- | --- |
| Creating and removing | `GenericModel.of(String)`, `init(Instance, Pos)`, `init(Instance, Pos, float)`, `destroy()`, `close()`, `isDestroyed()`, `getId()`, `getInstance()` |
| Settings before `init` | `setRenderMode(RenderMode)`, `getRenderMode()`, `setGlobalRotationInTransform(boolean)`, `isGlobalRotationInTransform()` |
| Position and size | `setPosition(Pos)`, `getPosition()`, `setGlobalRotation(double yaw)`, `setGlobalRotation(double yaw, double pitch)`, `getGlobalRotation()`, `getPitch()`, `setTurnSpeed(double)`, `setDetailDistance(double)`, `setGlobalScale(float)`, `getGlobalScale()`, `setHeadRotation(String, double)`, `getPivot()`, `getGlobalOffset()` |
| Looks | `setState(String)`, `getRenderState()`, `setBoneVisible(String, boolean)`, `isBoneVisible(String)`, `setGlowing(RGBLike)`, `setGlowing(Player, RGBLike)`, `setBrightness(int, int)`, `useWorldLight()`, `useWorldLight(int)`, `removeGlowing()`, `removeGlowing(Player)` |
| Owner and viewers | `setOwner(Entity)`, `getOwner()`, `addViewer(Player)`, `removeViewer(Player)`, `getViewers()` |
| Points on the model | `getLocator(String)`, `getLocatorRotation(String)`, `getVFX(String)`, `getBonePoint(String, Point)` |
| [Points as players see them](gpu-animation.md#keep-effects-in-step-with-the-model) | `getVisualLagTicks()`, `getVisualLocator(String)`, `getVisualLocator(String, int)`, `getVisualPosition(int)`, `getVisualGlobalRotation(int)`, `getVisualPitch(int)` |
| Attached models | `attachModel(GenericModel, String)`, `detachModel(GenericModel, String)`, `getAttachedModels()` |
| Seats | `mountEntity(String, Entity)`, `dismountEntity(String, Entity)`, `getPassengers(String)` |
| Nametags | `setNametag(String, Component)`, `bindNametag(String, Entity)`, `unbindNametag(String)`, `getNametag(String)` |
| Molang variables | `setMolangVariable(String, double)`, `getMolangVariable(String)`, `getMolangVariables()` |
| [Events](#events) | `eventNode()` |
| Collision | Minestom's `Shape`: `relativeStart()`, `relativeEnd()`, `intersectBox(...)` |

`setGlobalRotationInTransform(true)` is for animated models in CPU mode that turn often: the server then sends the new
direction together with the movement of the bones, instead of in an extra packet for every bone.

## `AnimationHandler`

Package `ca.atlasengine.multipart.animations`. Get it from `ModelEntity.animations()`. The direction is
`FORWARD`, `BACKWARD` or `PAUSE`.

| Method | What it does |
| --- | --- |
| `playRepeat(String)` | Loops an animation |
| `playRepeat(String, int blendTicks)` | Blends into it |
| `playRepeat(String, AnimationDirection)`<br>`playRepeat(String, AnimationDirection, int blendTicks)` | Sets the direction |
| `stopRepeat(String)` | Stops a loop |
| `playOnce(String)`, `playOnce(String, Runnable)` | Plays once, then runs your code |
| `playOnce(String, int blendTicks, Runnable)` | Blends in and back out |
| `playOnce(String, boolean override, Runnable)` | `false` moves only the bones the animation uses |
| `playOnce(String, AnimationDirection, boolean override, Runnable)` | Also sets the direction |
| `stopOnce(int blendTicks)` | Ends the `playOnce` animation early. Its code still runs. Returns `false` if there was none. |
| `stopAll()` | Stops everything and shows the resting pose |
| `playLayer(String layer, String animation)`<br>`playLayer(String layer, String animation, LayerOptions)` | Plays on a [layer](#play-two-animations-at-once) |
| `stopLayer(String)`, `stopLayer(String, int fadeTicks)` | Stops a layer |
| `setLayerWeight(String, double weight, int ticks)` | Changes the strength of a layer |
| `isLayerPlaying(String)`, `getActiveLayers()` | Which layers are running |
| `isPlaying(String)`, `getPlaying()`, `getRepeating()` | What is running |
| `getAnimation(String)`, `getAnimationNames()`, `animationPriorities()` | What the model has |
| `getAnimation(String).getMarkers()`, `.getMarkerTime(String)` | Blockbench timeline markers |
| `registerAnimation(String, JsonElement, int priority)`<br>`registerAnimation(ModelAnimation)` | Adds or replaces an animation while the server runs |
| `setEffectHandler(AnimationEffectHandler)` | Handles [keyframe effects](#sounds-and-particles) |
| `destroy()`, `close()` | Stops the handler. This also happens when the model is destroyed. |

## `GpuSettings`

Package `ca.atlasengine.multipart`. [Tuning](gpu-animation.md#tuning) explains what these do.

| Method | Default | JVM property |
| --- | --- | --- |
| `setDetailDistance(double blocks)` | 24 | `wsee.gpu.detailDistance` |
| `setCullDistance(double blocks)` | 8 | `wsee.gpu.cullDistance` |
| `setModelBytesPerSecond(double bytes)` | 8000 | `wsee.gpu.modelBytesPerSecond` |
| `setFitBudgetMicros(long micros)` | 12000 | `wsee.gpu.fitBudgetMicros` |
| `setCurveCacheSize(int curves)` | 4096 | `wsee.gpu.curveCacheSize` |

Without a method, as they are read once at the start: `wsee.gpu.poseThreads` and `wsee.gpu.fillCurves`.

## Gradle tasks

| Task | What it writes |
| --- | --- |
| `wseeGpuPack` | The [GPU pack](gpu-animation.md#build-the-pack), in `build/wsee/gpu-pack` |
| `wseeCompileModels` | Models for CPU rendering, in `build/wsee/assets`. `wseeGpuPack` runs it. |
| `wseeGenerateModels` | The [`Models` class](#use-names-from-your-models-safely). `compileJava` runs it. |

The settings go in the `wsee { }` block. See [Options](gpu-animation.md#options).

## Other classes

- `ModelLoader` (`ca.atlasengine.multipart`): `loadModel(String)`, `loadAnimations(String)`,
  `parseAnimations(String)` and `clearCache()`.
- `Quaternion` (`ca.atlasengine.multipart`): a rotation, created from X, Y and Z angles in degrees with
  `new Quaternion(Point)`.
- `ModelMath` (`ca.atlasengine.multipart`): `rotate(Point vector, Point rotation)`.
- `ca.atlasengine.multipart.mql`: evaluates Molang expressions.
- `ca.atlasengine.multipart.animationpack`: the GPU renderer. Internal.

## Upgrade from 13.x

WSEE 14 is for Minecraft 26.4.1 (Minestom `2026.12.17a-26.4.1`). Version 13 was for 26.2.

The dependency is now `ca.atlasengine:wsee`. Up to 13.x it was `net.worldseed.multipart:WorldSeedEntityEngine`.

The Java packages are now `ca.atlasengine.*`. Up to 13.x they were `net.worldseed.*`, so `net.worldseed.multipart` is now
`ca.atlasengine.multipart`. ParticleEmitter keeps `net.worldseed.particleemitter`.

With the new imports, code that only spawns models and plays animations still compiles. Your models keep using CPU rendering
until you load a GPU pack. After that, new models use the GPU by default, as described under
[Choose a render mode](gpu-animation.md#choose-a-render-mode).

These parts of the API changed:

| 13.x | 14.0.0 |
| --- | --- |
| `ModelEngine.offsetMappings`, `ModelEngine.diffMappings` | `getOffsetMappings()`, `getDiffMappings()`. Both are read-only. |
| `ModelEngine.getItems(...)` returns `HashMap` | Returns `Map` |
| `ModelEngine.getMQLPos(...)` declares reflection exceptions | Declares none |
| `PackBuilder.generate(...)` throws `Exception` | Throws `IOException` |
| `PackBuilder.applyInflate(...)` | Removed |
| `EmotePlayer.swingMainHand(boolean)`, `swingOffHand(boolean)` | `swingMainHand()`, `swingOffHand()` or `swingHand(PlayerHand, SwingAnimation)` |
| `ModelLoader.getCacheRotation(...)`, `addToRotationCache(...)` and the same for scale and translation | Removed |
| `BodyBone`, `Matrix3` | Removed |
