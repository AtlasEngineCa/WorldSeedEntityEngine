# Performance

[README](../README.md) · [API guide](api.md) · [GPU animation](gpu-animation.md)

With **GPU rendering**, there is one entity per model, posed on the player's GPU. With **CPU rendering**, there
is one entity per bone, moved by the server. All numbers are from Minecraft 26.4 without mods, with one player.

## What to expect

- **Large scenes gain the most.** With 303 models on a Ryzen 7 9800X3D, a tick takes 4.0 ms with GPU
  rendering and 34.9 ms with CPU rendering, and the server sends 6.7k packets per second instead of 618k.
- **Small scenes gain less.** With 103 mostly small models on a Ryzen 9 5900XT, a tick takes 2.0 ms with GPU
  rendering and 3.4 ms with CPU rendering. Below 50 small models, GPU rendering can cost 1 to 2 ms more.
- **More viewers and more bones favor the GPU.** The CPU sends every bone to every player.
- **Old integrated graphics are faster in CPU mode, on OpenGL.** A 2012 laptop with Intel HD 4000 draws 103 models at
  51 fps in CPU mode and 22 fps on the GPU. Point such players to **CPU mode** in the pack menu, or to `/pack cpu`.
- **Glowing models are expensive on weak graphics.** On the same laptop, turning off the glow of one large model
  raised the frame rate from 51 to 70 fps.

## Make your server faster

**Draw props that don't move on the CPU.** Use `RenderMode.CPU` for furniture and scenery. Such a model
sends no packets while it stands still, and it does not use one of the model's
[GPU slots](gpu-animation.md#set-the-number-of-gpu-slots), which limit how many copies of a model can be on the GPU.

**Choose the right tier for crowds.** If hundreds of one model are in view, make it a tier 1 model with `shader()`. See
[Choose a tier](gpu-animation.md#choose-a-tier-for-each-model).

You can trade detail for speed on the GPU in [Tuning](gpu-animation.md#tuning).

## Measure your own server

```shell
./gradlew benchmark
```

Run this in a copy of the WSEE repository, join `localhost` with Minecraft 26.4.1 and pick the pack for your
graphics card. The benchmark shows 100, 300, 1,000 and 2,000 walking models in each render mode and takes about
4 minutes.

The results are in `build/benchmark.csv`, which opens in any spreadsheet program. Each line has the scene, the
render mode, the time per server tick, and the packets and KB per second sent to you. Another run adds its
lines to the same file.

The server can't measure your frame rate. Press F3 to read it while the benchmark runs.

## Large and small models

The scenes mix small models with 15 or 22 bones and large ones with 91 animated bones. Of the 103, 303, 1,003 and 2,003
models, 1, 200, 400 and 700 are large. That is 1,705, 19,905, 47,355 and 87,605 bones. Measured in December 2026 with
version 14.0.0, as the average of two runs.

- **Up to 4 GPU models:** a pack with no more than four has all of them compiled into its shaders.
- **Shader-compiled** and **map texture** are the [tiers](gpu-animation.md#choose-a-tier-for-each-model) of a larger pack.
- **CPU:** one entity per bone.

### Client frame rate

![Frames per second on five systems](frame-rate.svg)

Frames per second at 4K:

| Hardware | Mode | 103 Models | 303 Models | 1,003 Models | 2,003 Models |
| --- | --- | ---: | ---: | ---: | ---: |
| **RTX 5070, Ryzen 7 9800X3D** | Up to 4 GPU models | 631 | **195** | **57.4** | **20.2** |
| | Shader-compiled | 608 | 107 | 34.0 | 14.6 |
| | Map texture (default) | 576 | 33.1 | 5.4 | 1.4 |
| | CPU | 441 | 27.8 | 5.3 | 1.5 |
| **RTX 5060 Ti 16 GB, Ryzen 9 5900XT** | Up to 4 GPU models | 738 | **147** | **37.5** | **14.4** |
| | Shader-compiled | 680 | 74.2 | 27.1 | 11.8 |
| | Map texture (default) | 711 | 20.0 | 2.7 | 0.9 |
| | CPU | 390 | 12.8 | 1.8 | 0.8 |
| **Apple M5 Pro**, at most 120 fps | Up to 4 GPU models | 120 | **120** | **63.9** | **25.9** |
| | Shader-compiled | 120 | 93 | 47.1 | 23.1 |
| | Map texture (default) | 120 | 37.7 | 7.5 | 1.6 |
| | CPU | 120 | 31.0 | 2.4 | 1.0 |
| **Intel Arc A380, Ryzen 9 5900XT** | Up to 4 GPU models | 122 | **62.5** | **27.5** | **11.3** |
| | CPU | 125 | 12.5 | 2.0 | 0.6 |
| **Ryzen 7 9800X3D, its own graphics** | Up to 4 GPU models | 58.5 | **35.9** | **22.5** | **15.4** |
| | CPU | 67.8 | 25.8 | 5.7 | 1.4 |

### Packets, data and entities

![Packets, megabytes and entities for each player](network.svg)

For each player at 20 ticks per second (TPS), measured on the Ryzen 7 9800X3D. Every packet counts, including the two
markers around each bundle of packets.

| | Mode | 103 Models | 303 Models | 1,003 Models | 2,003 Models |
| --- | --- | ---: | ---: | ---: | ---: |
| **Packets per second** | Up to 4 GPU models | 2.7k | 6.7k | 40.0k | 87.0k |
| | Shader-compiled | 4.0k | 8.1k | 45.1k | 98.5k |
| | Map texture | 3.9k | 12.2k | 53.3k | 114k |
| | CPU | 41.3k | 618k | 1.39M\* | 2.54M\* |
| **MB per second** | Up to 4 GPU models | 0.07 | 1.23 | 3.16 | 6.11 |
| | Shader-compiled | 0.19 | 1.28 | 3.93 | 7.88 |
| | Map texture | 0.17 | 6.64 | 14.6 | 26.6 |
| | CPU | 1.59 | 20.8 | 47.8\* | 87.7\* |
| **Entities** | GPU, all modes | 103 | 303 | 1,003 | 2,003 |
| | CPU | 1,615 | 19,815 | 47,015 | 86,915 |

\* CPU rendering cannot keep 20 TPS here. On the Ryzen 7 9800X3D it reaches 12.4 TPS with 1,003 models and 6.6 with
2,003. These values are worked out for 20 TPS.

### Server tick time

![Milliseconds per tick on three processors](tick-time.svg)

Milliseconds per tick. Above 50 ms, marked with ⚠, the server falls below 20 TPS.

| Server CPU | Mode | 103 Models | 303 Models | 1,003 Models | 2,003 Models |
| --- | --- | ---: | ---: | ---: | ---: |
| **Ryzen 7 9800X3D** | Up to 4 GPU models | 0.6 | **4.0** | **14.1** | **27.1** |
| | Shader-compiled | 1.0 | 5.2 | 15.4 | 29.9 |
| | Map texture | 0.8 | 6.2 | 16.2 | 32.1 |
| | CPU | 1.7 | 34.9 | 80.8 ⚠ | 152 ⚠ |
| **Ryzen 9 5900XT** | Up to 4 GPU models | 2.0 | **8.6** | **20.9** | **39.0** |
| | Shader-compiled | 1.8 | 8.5 | 22.5 | 42.5 |
| | Map texture | 1.8 | 10.0 | 25.4 | 46.1 |
| | CPU | 3.4 | 45.5 | 99.1 ⚠ | 194 ⚠ |
| **Apple M5 Pro** | Up to 4 GPU models | 3.8 | **5.9** | **12.7** | **23.3** |
| | CPU | 2.4 | 22.3 | 53.4 ⚠ | 97.7 ⚠ |

## Small models only

The same 103 models, plus only small ones.

![Frames per second with small models on two systems](small-fps.svg)

Frames per second at 4K:

| Hardware | Mode | 303 Models | 1,003 Models | 2,003 Models |
| --- | --- | ---: | ---: | ---: |
| **RTX 5070, Ryzen 7 9800X3D** | Up to 4 GPU models | 333 | 112 | 55.0 |
| | Shader-compiled | **363** | **148** | **82.8** |
| | Map texture (default) | 250 | 48.5 | 13.0 |
| | CPU | 179 | 38.1 | 11.5 |
| **RTX 5060 Ti 16 GB, Ryzen 9 5900XT** | Up to 4 GPU models | 287 | 60.7 | 32.1 |
| | Shader-compiled | **405** | **80.2** | **47.0** |
| | Map texture (default) | 194 | 28.6 | 8.4 |
| | CPU | 98.9 | 18.2 | 5.5 |

![Packets per second and milliseconds per tick with small models](small-server.svg)

On the Ryzen 7 9800X3D:

| | Mode | 303 Models | 1,003 Models | 2,003 Models |
| --- | --- | ---: | ---: | ---: |
| **Packets per second** | Up to 4 GPU models | 14.6k | 55.5k | 118k |
| | Shader-compiled | 17.3k | 63.2k | 131k |
| | Map texture | 17.2k | 63.8k | 135k |
| | CPU | 119k | 388k | 770k |
| **Milliseconds per tick** | Up to 4 GPU models | 2.0 | 8.4 | 17.8 |
| | Shader-compiled | 2.6 | 9.5 | 21.4 |
| | Map texture | 2.2 | 9.4 | 19.3 |
| | CPU | 6.0 | 22.9 | 48.1 |

## Which mode to use

- **Four GPU models or fewer:** the builder compiles all of them into the shaders. This is the fastest mode with large
  models.
- **More than four:** set `shader()` on the enemies that come in crowds, and leave everything else in the default tier.
- **The default tier in a crowd:** it draws 1.3 to 2 times the frames of CPU rendering with 303 or 1,003 small models. With
  hundreds of large models it draws about as many on the Ryzen 7 9800X3D, and 1.5 to 1.6 times as many on the Ryzen 9
  5900XT. It sends 2 to 5% of the packets with large models and 14 to 18% with small ones.

## Pack size and loading time

The first load is the slowest, because the graphics driver compiles the shaders and stores them.

![Seconds for the first load of four packs](load-time.svg)

On OpenGL, the window freezes while the shaders compile. More about size and memory:

| Pack | Result |
| --- | --- |
| **Four models** | 379 KB with 32 slots for each model, 498 KB with 256 |
| **200 tier 2 models**, 64 slots each (default) | First load 2.6 s and 2.9 GB of memory on an RTX 5070 |
| **200 tier 2 models**, 256 slots each | First load 7.3 s and 5.4 GB of memory on an RTX 5060 Ti. Needs more than the usual 2 GB of Java memory |
