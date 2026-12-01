# DistributeChunkGenerationMod (dcm)

Forge 1.20.1 mod that offloads world loading and chunk generation from a small friends' server to its players' PCs.
The design is in [docs/spec.md](docs/spec.md) (Rev.2, Japanese). Read the relevant section before changing a subsystem.

## Toolchain

- Minecraft 1.20.1, Forge 47.4.x, Java 17 (toolchain), official (Mojang) mappings.
- ForgeGradle 7 + `net.minecraftforge.renamer`; Gradle 9 wrapper (runs fine on JDK 21).
- 1.20.1 runs on SRG names in production: every Mixin target goes through the refmap.
  The deployable jar is `build/libs/dcm-<version>.jar` (from `renameJar`); `*-unobfuscated.jar` is dev-named and will not load in production.

## Commands

```
./gradlew build          # compile, test, renameJar
./gradlew test           # pure-Java unit tests (JUnit 5)
./gradlew runServer      # dev server in run/
./gradlew runClient      # dev client in run/
./gradlew runWorker      # worker mode (-Ddcm.mode=worker) in run-worker/
```

## Layout

`src/main/java/io/github/usun3n/dcm/`

| package | spec | role |
| --- | --- | --- |
| (root) | §1.3 | `DcmMod` entry, `DcmMode` (SERVER / CLIENT / WORKER) |
| `config` | §3.6 | ForgeConfigSpec: `serverconfig/dcm-server.toml`, `config/dcm-client.toml` |
| `net` | §7 | SimpleChannel `dcm:main`; handshake is login-phase (no configuration phase in 1.20.1) |
| `cache` | §4 | feature A: revisions, blob store, streaming, client DB |
| `client` | §4.3 | ClientChunkCache radius mixin, blob apply, task relay |
| `worker`, `worker.ipc` | §3.3 | separate-process worker: install, launch, IPC, generation side |
| `inject` | §3.5 | the only path from worker results into the world |
| `schedule` | §3.4, §5.2 | tiles, leases, locks, look-ahead scheduler |
| `finalize` | §6B | per-tick finalization budget |
| `fingerprint` | §3.1 | worldgen fingerprint |
| `mixin` | — | all mixins; registered in `dcm.mixins.json` |

## Design rules (do not break)

- Never wrap or replace `ChunkGenerator` / `NoiseBasedChunkGenerator`: it breaks the level.dat codec and `instanceof` checks in other mods.
- Never run a second `MinecraftServer` inside the client JVM; generation happens in the worker process.
- Everything written to the world must be vanilla format; removing the mod must leave a loadable world.
- Worker results enter the world only through `inject` and only under the §3.5 conditions.
- Any failure falls back to vanilla behaviour.
- B2 (decoration records) is frozen — see spec appendix B.

## Mixins

Add classes to `dcm.mixins.json` (`mixins` / `client` / `server`). Use `dcm$` prefixes for added members.
`injectors.defaultRequire` is 1, so a missed target fails loudly at startup.
