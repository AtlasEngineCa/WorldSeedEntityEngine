# WorldSeed Entity Engine (WSEE): notes for agents

WSEE renders Blockbench (`.bbmodel`) models with animations on a Minestom server for unmodified
Minecraft clients. Version 14 targets Minecraft 26.4.1 only. User docs: `README.md`,
`docs/api.md`, `docs/gpu-animation.md`, `docs/performance.md`.

## Layout

| Path | What it is |
| --- | --- |
| `src/main/java/ca/atlasengine/multipart` | Public API: `ModelEngine`, `GenericModel`, `ModelEntity`, `RenderMode`, `GpuSettings` |
| `.../multipart/animations` | Animation handler, Molang, frame providers |
| `.../multipart/animationpack` | GPU path on the server: curve fitting (`RuntimePosePredictor`), map transport (`RuntimePoseTransport`), the renderer that ties them together (`GpuModelRenderer`, `GpuPoseStreamer`, `GpuCarrierDisplay`), the file of fitted curves (`CurveFile`). A model that starts on the GPU never changes to the CPU |
| `.../multipart/ConfigProblem` | Red console lines for what an admin has set up wrong, each once. Report such problems there, and add new `wsee.*` properties to its list |
| `.../multipart/pack` | Pack chooser dialog and per-player settings |
| `src/main/java/ca/atlasengine/resourcepack` | `PackBuilder`: `.bbmodel` to CPU item models |
| `src/test/java` | Tests, and the demo server (`Main`, `showcase/`): a story in a gear city, one world per player (`Story`, `Stage`), then a city all share (`Show`, `Life`) |
| `src/test/resources/bbmodel`, `gear-city/particles` | The demo's models and particle effects. The demo copies them to `build/` and builds the pack there. The effects are for the shader only: their `components` emit 0 particles and end at once, because empty `components` mean an emitter that never ends |
| `gradle-plugin` | `ca.atlasengine.wsee` Gradle plugin; bundles `tools/*.py` |
| `tools` | Python pack builders and shader generators |
| `docs/render-tiers.svg` | The three-tier graphic shown in the README |

## The three render tiers

Every model is rendered one of three ways, chosen at pack build time.

1. **Shader-compiled** (`shader()`, `--shader-model`). Mesh and texture are tables in the
   generated core shaders. An instance needs a quarter of a map (small rigs) or one map.
   Fast in crowds; each model adds to the pack's first load. Meant for 3 or 4 common enemies.
2. **Map texture** (default for GPU models). Mesh and texture are stored in the tail rows of
   the model's own 128×128 map textures; a large model is split over several maps. The
   shaders do not grow with model count, so there is no limit on model types. Slower when
   hundreds of instances of one model are in view. Use for bosses and everything rare.
3. **CPU** (`cpu()`, `RenderMode.CPU`). One display entity per bone. For static props,
   and where instances go once a model's GPU instance limit is used up.

`maxInstances` (default 64) is the number of simultaneous GPU instances per model and world. In the plugin it is set
for all models or inside `models { zombie { maxInstances = 200 } }`; the tools call it `--channels` and
`--max-instances MODEL=N`. `models { }` is a container extension with one element per file (`WSEEModel`), which is
what gives the Kotlin DSL its generated accessors.

## How the GPU path works

- A model instance is one item display. Its item is a composite of `copper_golem_statue`
  special models whose texture is `minecraft:map/<id>`. That map is the only texture the pack
  or server controls in that draw; there is no second sampler to use.
- The server writes animation curves and predicted positions into the map (the "dynamic
  band"), a few ticks ahead. The vertex shader decodes them and poses every vertex. Playback
  runs 3 ticks behind.
- `tools/map_resident_bundle.py` builds tiers 1 and 2 and generates `entity.vsh/.fsh`,
  `rendertype_outline.vsh/.fsh` and `text.vsh` by patching vanilla's shaders.
  `tools/build_gpu_native_bundle.py` is the older "inline" builder, used by
  `build_gpu_pack.py --mode inline` and by `auto` for packs of four GPU models or fewer with
  no tier options.
- `render-pack.json` and `models/<n>/runtime_manifest.json` in the build output tell the
  server each model's map layout; `ModelEngine.loadRenderPack` reads them.

## Things that cost a day to rediscover

- **Drivers pay for a shader table once per place in the code that reads it**, times its
  size. A helper that is called in hundreds of places and reads a table makes the pack take
  minutes to load or run the client out of memory. Read tables from as few places as
  possible (see `sdigit` in `map_resident_bundle.py`).
- **Intel graphics up to Haswell compile vertex shaders with Mesa's old vec4 backend**, whose
  register allocator takes time with the square of the code. That is why `digit()` is one dot
  product: `protocol/map_palette.json` is ordered so that a color's value is arithmetic, and a
  table lookup there kept those drivers compiling for more than ten minutes.
- **Never index a matrix column with a variable in the shaders** (`edges[i]`): NVIDIA then runs
  the vertex shader several times slower.
- **Opposite sides of a cube share one carrier face** (`face_carrier.pair_faces`); the shader draws
  the side that faces the camera, which halves the vertices.
- **A small error in a model's heading is a large one at the end of its tail.** Judge the accuracy
  of predicted roots there (`NativeRootTrackTest.aFlyingDragonsTailMovesSmoothly`), not at the pivot.
- **A loop lasts exactly `length` ticks, not `length + 1`.** Most clips end on the pose they began
  with, so an extra tick makes every loop stop for a moment. A clip that ends on another pose
  moves over to its first frame during its last tick (`BoneAnimationImpl.frameAt`). The playback
  test compares the client with the server's animation, so it cannot see a pause that both have;
  its `TAIL` lines report how far the end of a tail jumps where two curves meet. Their "off by" and
  "twitch" values guess the motion between ticks, and are too high where a clip turns sharply.
- **`CurveFile` only accepts a file of the same engine classes** (`FITTER`, by the hash of their bytes). Compiling one
  of them again can make another version even if only a comment changed: the file then has to be filled again.
- **Working out a tick (`GpuPoseStreamer.prepare`) must change nothing outside its own model**: with
  `wsee.gpu.poseThreads` above 1 it runs beside other models. `./gradlew test -PposeThreads=4` tests that way.
- **NVIDIA Vulkan** reserves gigabytes of VRAM for a large `const` table in a fragment
  shader; non-`const` tables split into small pieces (`tools/chunk_tables.py`) avoid it.
  **Apple/MoltenVK** needs `const`. **NVIDIA OpenGL** fails to link a shader with more than
  about 4,096 table entries (error C5041), and the client then drops the whole server pack.
- **The client is CPU-bound in crowds.** Vanilla 26.4 searches a list of the frame's distinct
  textures each time consecutive draws change texture, so frame time grows with the square of
  the number of distinct maps in view. Fewer maps per instance is what makes crowds fast.
- **Every channel is pack JSON the client must parse.** 200 models × 64 channels loads on a 2 GB client heap,
  200 × 256 does not.
- **A failed shader fails the whole pack.** Run `python3 tools/check_shaders_26_4.py
  <resource-pack.zip>` on every generated pack: it compiles all 56 pipelines the client does.
- Mojang's extracted vanilla shader sources (`tools/vanilla-26.4`) must never be published.

## Building and testing

```sh
./gradlew build                      # library and plugin, with tests
./gradlew demoServer                 # demo on localhost:25565; a plain start needs no options
./gradlew buildDemoPack              # compiled demo models, which six of the tool tests read
cd tools && python3 -m unittest      # tool tests
./gradlew test --tests '*GpuPlaybackFidelity*'   # client playback against the animation; reports in build/gpu-playback-fidelity-<n>.txt
python3 tools/build_gpu_pack.py --help
```

The tests that play a GPU pack need Minecraft's shaders in `tools/vanilla-26.4/assets` and are skipped without
them. The first `demoServer` start puts them there, or `python3 tools/extract_vanilla_shaders.py --jar <26.4.1.jar>`.

The demo's story has a fixed length in ticks (`Stage`, `Story`). `-Ddemo.port`, `demo.packPort`, `demo.packUrl`
and `demo.stories` are for operators; every other setting is a constant or in the `demoServer` task.

Load time and frame rate differ a lot between GPU drivers. A change to the shaders or the pack
layout is not verified until a real 26.4.1 client has loaded the pack cold and drawn a crowd, on
NVIDIA and on Mesa at least. Do not run large-pack client loads without a memory limit on the
client process: a bad pack can take tens of gigabytes.
