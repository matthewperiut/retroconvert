# RetroConvert

Automatically converts **Babric** b1.7.3 mods to **Ornithe** at launch by
rewriting their intermediary bytecode in place.

Both toolchains run the same fabric loader against the same Minecraft b1.7.3,
but each invented its own intermediary names for Mojang's obfuscated code:

| | classes | methods | fields |
|---|---|---|---|
| Babric intermediary | `net/minecraft/class_N` | `method_N` | `field_N` |
| Calamus gen2 (Ornithe) | `net/minecraft/unmapped/C_NNNNNNNN` | `m_NNNNNNNN` | `f_NNNNNNNN` |

Since both schemes use globally unique tokens, a babric mod can be converted
to an ornithe mod by a direct token-for-token rewrite — no recompilation, no
sources, no internet. RetroConvert ships a precomposed
`babric -> calamus gen2` map (built by joining both intermediaries over the
official obfuscated names of the b1.7.3 client and server jars) and applies it
with ASM, which fabric loader already provides at runtime.

## What it does at launch (`preLaunch`, before any game class loads)

1. Scans every `mods/*.jar`, keyed by sha256 in `config/retroconvert/cache.json`
   (new files only; delete the json to force a full rescan). Anything named
   `*retroconvert*` (and the `retroconvert` mod id) is never touched.
2. Detects the toolchain, recursing into nested `META-INF/jars/` — umbrella
   mods like StationAPI keep all their classes in nested jars. Calamus tokens
   → already ornithe; babric tokens → convert; neither → leave alone. Within
   one jar calamus tokens win, because hand-ported mods are known to keep
   stale babric-looking strings; a babric nested jar still triggers
   conversion, during which each nested jar is judged individually.
3. For babric jars, rewrites:
   - class bytecode: every class/method/field reference, declaration,
     signature, and stack frame
   - mixin annotations — both refmap-less string targets
     (`@Inject(method = "method_1977")`) and `@Mixin(class_475.class)` refs
   - the refmap json, accesswidener/classtweaker, and `fabric.mod.json`
   - string constants, so reflection by intermediary name keeps working
     (e.g. a `getField("field_220")` candidate becomes `"f_92455821"`)
   - nested `META-INF/jars/*.jar` (jar-in-jar), recursively
   - `com.matthewperiut.accessoryapi` → `com.periut.accessoryapi`
     (the package moved in the ornithe port of AccessoryAPI)
4. Moves the original into `config/retroconvert/originals/` and writes
   `<name>-ornithe.jar` into `mods/` in its place.
5. The moment a conversion is committed, the loader's grip on the mods folder
   is released (its jar handles and per-mod filesystems are closed — that
   session was abandoned anyway), so the file swaps run inline even on
   Windows, where those handles are hard locks.
6. Then fabric loader is restarted from the top **inside the same JVM**: the
   stale half-initialized loader is abandoned and a fresh,
   classloader-isolated copy boots over the now-converted mods folder — no
   visible restart at all. Where that isn't possible (dev environment, exotic
   launchers) it falls back to a dialog asking for one manual restart.
   Disable the in-JVM relaunch with `-Dretroconvert.relaunch=false`.

Mods that already migrated to ornithe APIs (StationAPI, etc.) keep working —
references to non-minecraft mod classes are untouched.

## StationAPI and GCAPI: converted from the latest Babric release

When a `stationapi` or `gcapi3` mod is in `mods/`, RetroConvert keeps it at the
newest Babric release, converted here. Nothing prebuilt for Ornithe is
downloaded.

- **Source:** `https://maven.glass-launcher.net/releases`. Each jar is checked
  against the maven's `.sha512`. GCAPI needs Glass Networking
  (`glassnetworking`), which is installed the same way.
- **Libraries:** Guava 33.5.0, failureaccess 1.0.3 and commons-lang3 3.17.0 are
  nested into mods that use them (Ornithe ships much older ones). They come from
  Maven Central, checked against hashes pinned in `Upstream.java`.
- **Check before install:** every class, member, mixin target and injection
  point of the converted jar is resolved against the game. A release that does
  not fit is skipped; `config/retroconvert/upstream/*.rejected.txt` lists every
  name that failed, and the last working version stays. Delete that file to
  retry.
- **Offline:** everything is cached in `config/retroconvert/upstream/`. The
  first download is about 40 MB and the Glass maven can be slow (minutes);
  progress is logged.
- A newer jar is never downgraded, and a hand-built Ornithe jar you added
  yourself is left alone.

Clients and servers update independently, so after a new upstream release the
two can differ until both have launched with network access.

Not reproduced from the 1.0.x prebuilt port: its STARAC/LWJGL3 early loading
screen support for StationAPI.

The bundled game index (`game-b1.7.3.jar`, names and signatures only) has no
method bodies, so at launch `@At` points inside game methods are not checked.
To check them too, and the current and previous real releases:

```sh
./gradlew test -PupstreamTests -PgameJar=/path/to/merged-calamus-gen2.jar
```

## Java agent mode (fully invisible, even on the first launch)

The same jar doubles as a java agent. Add to the JVM arguments (Prism
Launcher: instance → Settings → Java → JVM arguments):

```
-javaagent:mods/retroconvert-1.0.0+mcb1.7.3.jar
```

The relative path works as-is: Prism, MultiMC and the vanilla launcher all set
the working directory to the instance's minecraft folder, so the agent is the
very jar already sitting in `mods/` — nothing else to configure, and the same
line works for every instance.

`premain` then converts babric mods **before fabric loader scans the mods
folder**: no file is locked yet, so there is never a restart, a relaunch, or a
deferred Windows swap. The in-game pass notices the agent already ran and
skips itself. The game directory is found automatically — agent argument
(`-javaagent:...=/path/to/.minecraft`), the MultiMC/Prism `INST_MC_DIR`/
`INST_DIR` environment variables when exported, the `--gameDir` program
argument, then the working directory; the first candidate containing a `mods`
folder wins.

## Headless usage

The exact same pipeline can be run against any mods folder without the game:

```sh
./gradlew runConverter --args="/path/to/.minecraft/mods"
```

## Gradle plugin: using a mod from the other intermediary

`com.periut.retroconvert` adds `retroconvert.localize(...)`, which converts a
dependency to the workspace's intermediary on the way in:

```groovy
dependencies {
	modImplementation retroconvert.localize("net.modificationstation:StationAPI:2.0.0-alpha.6.2")
}
```

It hands the dev runtime the converted jar plus everything nested in it (mods
and plain libraries). A babric jar localized into an ornithe workspace also gets
the libraries babric provides and ornithe does not (Guava 33, commons-lang3);
turn that off with `retroconvert.environmentLibraries = false`. The pom's
transitive dependencies are not added; declare any you need normally.

Applying the plugin to the root project gives every subproject its own
`retroconvert` extension, so subprojects call `retroconvert.localize` directly.

## Regenerating the mapping

`src/main/resources/retroconvert/babric-to-calamus-b1.7.3.tsv` is produced by
`tools/compose_mappings.py` from:

- babric intermediary: `https://github.com/babric/intermediary/raw/master/mappings/b1.7.3.tiny`
  (tiny v1: `intermediary | glue | server | client`)
- calamus gen2 intermediary: `net.ornithemc:calamus-intermediary-gen2:b1.7.3:v2`
  from `https://maven.ornithemc.net/releases`
  (tiny v2: `intermediary | clientOfficial | serverOfficial`)

The composer joins the two over the official client/server namespaces and
emits `c`/`m`/`f` token rows plus owner-aware `M`/`F` rows for bundled-library
members (argo, paulscode, ...) that babric left at their original names but
calamus renamed.

## Limitations

- A babric mod that fails fabric-loader dependency resolution outright
  crashes before any entrypoint runs — RetroConvert cannot rescue that;
  remove the offending jar manually.
- Restoring an already-converted original back into `mods/` next to its
  converted output gives the loader two jars with the same mod id.
- Only b1.7.3 is supported, by design (babric only targets b1.7.3).
