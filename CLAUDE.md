# DistributeChunkGenerationMod (dcm)

Forge 1.20.1 mod that offloads world loading and chunk generation from a small friends' server to its players' PCs.
The design is in [docs/spec.md](docs/spec.md) (Rev.2.1, Japanese). Appendix C records what the 1.20.1 code
confirmed and where the implementation deviates from the main text — read it before changing a subsystem.

## Toolchain

- Minecraft 1.20.1, Forge 47.4.x, Java 17 (toolchain), official (Mojang) mappings.
- ForgeGradle 7 + `net.minecraftforge.renamer`; Gradle 9 wrapper (runs fine on JDK 21).
- 1.20.1 runs on SRG names in production: Mixin targets go through the refmap, `@Shadow` members and
  all Minecraft calls are renamed by `renameJar`. The deployable jar is `build/libs/dcm-<version>.jar`;
  `*-unobfuscated.jar` is dev-named and will not load in production.
- Unit tests run on plain JUnit with Minecraft classes on the classpath but **no bootstrap**: anything that
  touches registries (`Registries`, `BuiltInRegistries`) in a static initializer breaks tests.

## Commands

```
./gradlew build          # compile, test, renameJar
./gradlew test           # JUnit 5
./gradlew runServer      # dev server in run/ (RCON 25575, password dcmdev — see run/server.properties)
./gradlew runClient      # dev client in run/
./gradlew runServer -PdcmWorker            # worker mode in run-worker/ (IPC 127.0.0.1:25599, token devtoken)
./gradlew runServer -PdcmSameWorkerCheck   # server; cross-checked tasks may repeat on one worker (determinism test)
python tools/rcon.py "dcm stats"
python tools/compare_worlds.py <worldA> <worldB> --from X Z --to X Z
```

`run/eula.txt` and `run-worker/eula.txt` must be created by the user (Minecraft EULA); never write them.

## Modes (one jar)

`DcmMode`: SERVER (dedicated server), CLIENT (game client; integrated server does nothing DCM),
WORKER (`-Ddcm.mode=worker`, a headless Forge server launched by the client).

## Layout

`src/main/java/io/github/usun3n/dcm/`

| package | spec | role |
| --- | --- | --- |
| (root) | §1.3 | `DcmMod`, `DcmMode`, `DcmServerEvents` |
| `server` | — | `DcmServer` (per-server services), bundle, upload reassembly, worker links (player / IPC harness) |
| `config` | §3.6 | `serverconfig/dcm-server.toml`, `config/dcm-client.toml` |
| `net` | §7 | `DcmMessages` (all packets), `DcmNetwork` (channel), `ServerNetHandler`, `ClientBridge` |
| `cache` | §4 | `.dcb` blob files/store, save-time capture, `BlobStreamer`, view-distance clamp |
| `client` | §4.4, §3.3 | `DcmClient`, `ClientCache`, `WorkerManager`, `WorkerInstaller`, consent screen |
| `task` | §3.4, §5, §6A | `TaskService` (planning, leases, locks, results), `ChunkBatch`, `ChunkNbtInspector`, `GeneratedIndex` |
| `inject` | §3.5 | `Injector`: the only path from worker results into the world |
| `worker`, `worker.ipc` | §3.3 | `WorkerRuntime`, `GenerationEngine`, IPC framing/protocol/client |
| `schedule` | §3.4 | tiles, 4-colour locks, spiral cursor |
| `finalize` | §6B | `FinalizeGate` (wired), `FinalizeBudget`, `FinalizeQueue` (not wired, v2) |
| `fingerprint` | §3.1 | per-component worldgen fingerprint |
| `mixin` | — | all mixins, registered in `dcm.mixins.json` |

## Design rules (do not break)

- Never wrap or replace `ChunkGenerator` / `NoiseBasedChunkGenerator` (level.dat codec, `instanceof` checks).
- Never run a second `MinecraftServer` inside the client JVM; generation happens in the worker process.
- Everything written to the world is vanilla format; removing the mod must leave a loadable world.
- Worker results enter the world only through `Injector`, only for chunks without a ChunkHolder whose on-disk
  state still equals the task input, and only while the lease is valid.
- The streamer must not load chunks locked by a task (it would revoke the lease).
- Any failure falls back to vanilla behaviour. B2 is frozen (spec appendix B).

## Runtime verification without a game client (spec §10.2 harness)

1. User creates `run/eula.txt` and `run-worker/eula.txt`.
2. Both `server.properties` use `level-seed=20261201`. For a quick test set in
   `run/world/serverconfig/dcm-server.toml`: `pregen.radius = 256`.
3. `./gradlew runServer -PdcmWorker` then `./gradlew runServer` (two Gradle runs in parallel work), then
   `python tools/rcon.py "dcm debug worker attach 25599 devtoken" "dcm worker list" "dcm stats"`.
4. Pregen tiles are injected; `forceload add -256 -256 255 255` makes the server finish them.
5. Generate the same area in a reference world with DCM disabled (another `level-name` whose
   `serverconfig/dcm-server.toml` has `b1.enabled=false`, `cache.enabled=false`) and compare with
   `tools/compare_worlds.py`. Vanilla itself differs by ~200 blocks per chunk between two generations
   (decoration order), so compare against two reference worlds, not against zero. Results: spec C.5.
6. Mismatching chunks of cross-checked tasks are dumped to `world/dcm/mismatch/` (both versions, compressed NBT).

Pregen centre must be away from spawn: the spawn area is always loaded, and loaded chunks cannot be locked.
