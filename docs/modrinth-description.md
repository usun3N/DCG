# Distributed Chunk Generation (DCG)

**Offload chunk generation and distant chunk loading from small friends' servers to participating players' PCs.**

> **Beta Release (0.2.0) — Built for trusted friends / private community servers.**
> Please read the **Transparency & Security** section below before installing.

---

## Why DCG?

Running a modded 1.20.1 Forge server on modest hardware (e.g., a 2-core home server with 2–3 GB RAM) usually hits two walls fast:
1. **Chunk generation spikes** peg the CPU as soon as 2+ players explore in different directions.
2. **Wide view distances** fill server RAM with thousands of chunks that are only there to look at.

**DCG** solves both by pooling participating players' spare CPU power for terrain generation and serving distant chunks from compressed disk blobs + client-side cache — without changing vanilla world format.

---

## Key Features

### 1. Distant Blob Cache (Feature A)
- Keeps only the active **simulation distance** loaded in server memory, while streaming the outer visual ring (up to `view-distance`) directly from compressed disk blobs.
- Clients cache received chunks locally in `dcg-cache/`, cutting re-transmission by **up to ~97%** on revisit or reconnect.
- Compatible with **Distant Horizons** on the client (Vanilla near + DCG real-block mid-range + DH far LODs).
- Safe fallback: if another mod conflicts with cache mixins or throws at runtime, DCG automatically disables only the client cache and falls back to vanilla without crashing.

### 2. Distributed Exploration Generation (Feature B1)
- Predicts each player's travel direction and speed, offloads heavy base terrain generation (`CARVERS` stage) ahead of them to connected players' background workers, and injects results safely into the server world.
- Benchmarks each worker at startup and dynamically scales concurrency to each PC's capacity.
- More players online = more worker threads helping everyone explore smoothly.

### 3. Idle Distributed Pregeneration (Feature P) & Finalize Budget
- Uses idle player PCs to pregenerate chunks up to `FEATURES` (including decoration) while keeping server MSPT near idle (~0.3–1.0 ms).
- Caps extra tick time spent on server-side finalization (`finalize.budgetMs`) to smooth out lag spikes.

---

## Real-World Benchmarks

- **Vanilla 1.20.1 (1 worker, creative & elytra flight)**: **85–87%** B1 hit rate, server **4.6–9.5 ms MSPT**, **97%** cache bandwidth savings on reconnect.
- **Heavy worldgen datapack (`JJThunder To The Max`) × 6-player multiplayer test (96 worker threads total)**:
  - **26,557 chunks** injected across 1,740 tasks (**90.8%** overall hit rate; **99.0%** during peak 6-worker flight)
  - **0 mismatches** across 6 independent PCs under random cross-checking
  - **11–21 ms MSPT** during 6-player exploration & elytra flight, **0 crashes**

---

## Installation

- **Requirements**: Minecraft **1.20.1**, Forge **47.4.x** (tested on `47.4.29`), Java 17.
- **Both Server and Client**: Place `dcg-0.2.0.jar` in `mods/`.
  - Datapacks (`world/datapacks`) and common modpack server configs (`config/`, `kubejs/`) are synced automatically to workers when `worldgenConfigs` is left empty. Credentials in those files (tokens, passwords, webhook URLs, API keys) are blanked before they are sent.
- **Recommended `server.properties`**:
  ```properties
  view-distance=20
  simulation-distance=6
  sync-chunk-writes=false
  ```

### Commands
- `/dcg workers` — (All players) Show active workers, current task share, speed, and compact session total.
- `/dcgc` — (Client) Show local cache hits and background worker status.
- `/dcg stats`, `/dcg worker list|enable|disable`, `/dcg pregen start|pause|status|reset`, `/dcg blob rebuild <radius>` — (OP) Server administration.

---

## Transparency, Consent & Security

Please note the following design details before using DCG:

1. **Optional Background Worker (Explicit Consent Required)**:
   - On first connection to a DCG-enabled server, the client displays a **Minecraft EULA consent screen** (English / Japanese).
   - **Nothing is downloaded or written until the player explicitly clicks "I agree, run the worker".**
   - After consent, DCG downloads the official Forge server installer from **official Forge Maven (`maven.minecraftforge.net`)** once into `.minecraft/dcg-worker/` and runs a low-priority headless worker process in the background while connected.
   - Progress is shown on the action bar. Players can disable the worker at any time in `config/dcg-client.toml` (`worker.enabled = false`), and the worker automatically pauses when FPS drops below the configured floor or on laptop battery power.
2. **Trusted Friends' Servers**:
   - To generate identical terrain, workers receive the server's `level.dat` (world seed) and worldgen bundle. If you run a public server where the world seed must stay secret, set `b1.enabled = false` in `world/serverconfig/dcg-server.toml` to use only the distant blob cache.
3. **World Safety & Validation**:
   - All injected chunks use **100% vanilla save format** — removing DCG leaves a fully loadable vanilla world.
   - Every uploaded chunk is validated (NBT structure, registered block/biome/entity IDs, expected status) and randomly cross-checked across workers. Existing or currently loaded chunks are never overwritten.
