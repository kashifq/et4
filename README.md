# ET4

A single-user, local desktop AI agent + UI host built around the
[`ds4`](../ds4) inference engine, via the Java Panama FFI (`java.lang.foreign`).
See [DESIGN.md](DESIGN.md) for the architecture and rationale.

Current status: **multi-turn chat works** (milestones 1–2). Kotlin drives `ds4`
in-process through a `libds4.dylib`, keeping one live `ds4_session` and a growing
token transcript; `ds4_session_sync` reuses the KV prefix each turn, so history is
never re-tokenised or recomputed (no resend-history pattern).

## Toolchain

- Temurin **JDK 25** (FFM/Panama is final since JDK 22 — no `--enable-preview`)
- Gradle **9.5.1** (runs on JDK 25), Kotlin **2.3.20**
- Clikt **5.0.3** for CLI argument handling

## Build the engine library

`libds4.dylib` is built by [`build-libds4.sh`](build-libds4.sh), which compiles ds4's
core engine objects via ds4's own Makefile and links them into a shared library here —
**no change to the ds4 Makefile**:

```bash
./build-libds4.sh        # → native/libds4.dylib (default symbol visibility exports the ds4.h API)
```

`run.sh` and `./gradlew run` build it automatically when `native/libds4.dylib` is
missing; re-run `./build-libds4.sh` (or `rm native/libds4.dylib`) after changing ds4.

ET4 needs exactly **one local, unpushed** ds4 *source* change: a `MTLLanguageVersion4_0`
pin in `ds4_metal.m` so the Metal 4 tensor fast path works under a JVM host (perf-only —
ET4 runs fine without it on legacy kernels). Canonical diff:
[`ds4-patches/ds4-et4-local.patch`](ds4-patches/ds4-et4-local.patch); rationale + how to
keep it across `git pull` from `antirez/ds4` in `../ds4/ET4_PATCHES.md`.

## Configuration

The model and library paths default to the `et4.model` / `et4.lib` properties in
[`gradle.properties`](gradle.properties), which the `run` task forwards to the app.
Set them once and just `./gradlew run`. They are machine-specific — override per
machine in `~/.gradle/gradle.properties` (or with `-Pet4.model=...`) to keep them
out of version control. The `--model` / `--lib` flags (and `DS4_LIB`) still win.

## Run

**Interactive (recommended): plain `java`, no Gradle at run time.** Gradle's daemon
isn't meant to host a REPL — its animated console repaints over your input line. The
`run.sh` launcher assembles the classpath once (via `installDist`) then execs `java`
directly from the ds4 checkout, giving a real TTY:

```bash
./run.sh                                   # interactive multi-turn chat
./run.sh --prompt='Why is the sky blue?' --max=120
```

The equivalent raw command it runs:

```bash
cd /Users/kashif/code/ai/ds4   # Metal sources load relative to CWD
java --enable-native-access=ALL-UNNAMED \
  -Det4.lib=/Users/kashif/code/ai/et4/native/libds4.dylib \
  -Det4.model=$PWD/ds4flash.gguf \
  -cp /Users/kashif/code/ai/et4/build/install/et4/lib/'*' ai.et4.MainKt
```

**Via Gradle (quick dev):** `org.gradle.console=plain` (set in `gradle.properties`)
stops the console repaint, so the REPL is usable here too:

```bash
./gradlew run                                          # model from gradle.properties
./gradlew run --args="--model=/path/to.gguf --prompt='hi' --max=120"
```

Options (Clikt; `--help` lists them): `--model=<path.gguf>` `--prompt=<text>`
`--system=<text>` `--temp=<float>` `--max=<tokens>` `--ctx=<size>`
`--think=none|high|max` `--greedy` `--progress` (prefill bar on stderr, off by
default) `--lib=<libds4.dylib>` (or `DS4_LIB`). With
neither `--model` nor `et4.model` set it runs the FFI smoke test only. Without
`--prompt` you get an interactive loop; type `/exit` or Ctrl-D to quit.

## IntelliJ

Open the project via `build.gradle.kts` (IntelliJ imports the Gradle model). Two
shared run configurations are committed under `.idea/runConfigurations/`:

- **ET4 Chat** — runs `ai.et4.MainKt` against the model, with
  `--enable-native-access=ALL-UNNAMED` and working dir set to the ds4 checkout.
- **ET4 Smoke (no model)** — FFI plumbing check only.

### Working directory note

The ds4 Metal backend loads its shader sources at runtime from `metal/*.metal`
relative to the process working directory, so the Gradle `run` task sets
`workingDir` to the ds4 checkout (override with `-Pds4Dir=/path/to/ds4`). A future
milestone will bundle the `metal/` sources with the app. See DESIGN.md §6.6.

## Layout

```
build.gradle.kts                     application + jvmToolchain(25) + native-access flag + clikt
src/main/kotlin/ai/et4/Ds4.kt        Panama bindings + Conversation layer (transcript, sampling,
                                     UTF-8 streaming, interrupt/rollback, upcall stubs)
src/main/kotlin/ai/et4/Main.kt       Clikt CLI: smoke test / single turn / interactive chat
.idea/runConfigurations/             shared IntelliJ run configs
DESIGN.md                            architecture
```
