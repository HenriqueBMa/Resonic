# Resonic

**A Minecraft world generator where the land is shaped by water.** Continents come from moving tectonic plates and are worn down by rain; rivers find their own way to the sea, grow as streams join them, and build deltas where they reach the ocean. Biomes follow the climate the terrain creates.

A Fabric mod for Minecraft 1.21.11.

![Rivers winding through taiga to the sea, with a lake and its islands](docs/rivers-and-lakes.jpg)

## Features

- **Tectonic continents:** mountain belts where plates collide, rift valleys where they pull apart, island arcs, mid-ocean ridges and trenches.
- **Volcanoes:** cinder cones, stratovolcanoes, shield volcanoes and calderas, active, dormant or extinct, with lava flows, lava lakes and volcanic islands.
- **Rivers that make sense:** every river starts as a creek and grows downstream, stepping down in small falls and waterfalls, meandering, splitting around islands and leaving oxbow lakes. Fast rivers have stony banks.
- **Lakes** along rivers and in natural hollows, and enclosed inland seas.
- **Deltas** shaped by river, waves or tides: bird's-foot claws, rounded fans, or dense nets of tidal channels.
- **Coasts** of sandy beaches, long flat beaches, cliffs, sea stacks and arches.
- **Glaciers** in high mountains and ice sheets near the poles, with moraines where they end.
- **Biomes from climate:** vanilla biomes placed by temperature, rainfall, altitude and terrain.
- **Villages** that settle on flat ground and build bridges over rivers.

## Screenshots

| | |
|:---:|:---:|
| ![Tectonic plates on the /resonic map](docs/plates.webp)<br>Plates on the `/resonic map`: collisions, rifts and ridges | ![A stratovolcano](docs/stratovolcano.webp)<br>A stratovolcano |
| ![A tide-dominated delta](docs/tide-delta.jpg)<br>A tide-dominated delta | ![Alpine glaciers](docs/alpine-glaciers.jpg)<br>Alpine glaciers |
| ![A green river valley through the desert](docs/desert-humidity.webp)<br>Rivers bring green land through the desert | ![Badlands](docs/badlands.jpg)<br>Badlands |
| ![A waterfall in the mesas](docs/mesa-waterfall.webp)<br>A waterfall in the mesas | ![A village bridge in the savanna](docs/savanna-bridge.webp)<br>A village bridge in the savanna |
| ![A young impact crater](docs/impact-crater.webp)<br>A young stony-iron impact crater | |

## Installing

Requires Minecraft 1.21.11, [Fabric Loader](https://fabricmc.net/) and [Fabric API](https://modrinth.com/mod/fabric-api).

1. Put the Resonic jar and Fabric API in your `mods` folder.
2. When creating a world, choose **Resonic** as the world type (or a taller variant, up to 4x height), and press **Customize** for its options.

On a server, Resonic runs on the server only: players join with a vanilla client. Set `level-type` in `server.properties` to a Resonic preset, such as `resonic:y1`.

Settings are saved with each world; `config/resonic.json` holds the defaults for new worlds.

## Commands

- `/resonic map [radius]` writes an interactive HTML map of the terrain, rivers, deltas and climate around you.
- `/resonic volcanoes` and `/resonic impacts` list the volcanoes and impact craters nearby.
- `/resonic centre` gives the numbers to remake a world centred on where you stand.

## Building

```
gradlew build
```

The mod jar is written to `build/libs/`. Java 21 is needed.

The terrain itself is computed in `core/`, plain Java with no Minecraft code, which can be run and tested on its own (`core.terrain.TerrainDemo`). The mod, in `src/`, turns it into blocks.

## License

[MIT](LICENSE), copyright HenriqueBMa.
