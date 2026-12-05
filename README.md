# ATLAS CAN Bench

PC tool for ATLAS CAN nodes: find the nodes on the bus, watch every channel live, graph and record to CSV, drive outputs, and see the raw CAN traffic. Runs on Windows, macOS and Linux.

![Hardware Manager](docs/images/hardware_manager.png)

## Download

Get **AtlasCanBench.jar** from the [Releases](../../releases/latest) page.

## Requirements

- Java 22 or newer, for example [Eclipse Temurin](https://adoptium.net). Check with `java -version`.
- A CAN connection. Either:
  - **Any ATLAS node** plugged in by USB. Every node has a built-in USB-to-CAN bridge, so no separate adapter is needed.
  - A **PEAK PCAN-USB** adapter, with PEAK's PCAN-Basic library installed (PCANBasic.dll on Windows, libPCBUSB.dylib on macOS, libpcanbasic.so on Linux).

## Run

Double-click the jar, or from a terminal in its folder:

```
java --enable-native-access=ALL-UNNAMED -jar AtlasCanBench.jar
```

Add `--sim` to start with a simulated bus, to learn the screens without hardware.

## Connect

1. Plug a node into the computer by USB. Close any other program using its port, such as Thonny.
2. Set **Adapter** to *USB-CAN bridge (ATLAS board / Pico)*.
3. Pick the node's port: `COM3`, `COM4` … on Windows, `/dev/cu.usbmodem…` on macOS, `/dev/ttyACM0` on Linux. Click ⟳ to rescan.
4. Leave the speed at **500 kbit/s**, click **Connect**, then **Find nodes**.

On Linux, if the port won't open, add yourself to the `dialout` group: `sudo usermod -aG dialout $USER`, then log out and back in.

## What's in it

| Tab | What it does |
| --- | --- |
| Hardware Manager | Lists the nodes with their number, type, state and error counts. Per-node settings: relay buttons, analog output ranges, thermocouple types, node ID. |
| Multimeter | Every channel as a live tile. Double-click a tile to set its name, unit and scaling. |
| Recorder | Live graphs; records the ticked channels to CSV. |
| Bus Monitor | One row per CAN ID with its data, count and rate. Send frames by hand. |

Settings are saved in `.atlas_can_bench.properties` in your home folder. **Config ▾** saves and loads named setups.

## Build from source

Needs JDK 22 or newer.

```
sh build.sh        # macOS / Linux
build.bat          # Windows
```

This writes `AtlasCanBench.jar`. Publishing a release with a version tag (for example `v1.0`) builds the jar and attaches it to that release.
