# ET4 — Design Document

> **ET4** is a single-user, local desktop AI agent + UI host built around the
> [`ds4`](../ds4) inference engine. The name is a play on the HAL/IBM meme: HAL is
> IBM shifted back one letter; **ET4 is `ds4` shifted forward one** (`d→e`, `s→t`).
> The friendly one, not the one that locks you out of the airlock.

> Supersedes the earlier `et4/agents.md` ("Project DwarfStar Native Kotlin"),
> whose load-bearing technical claims were inaccurate (Compose Desktop is not
> native ARM64 machine code; the "zero-hop memory-mapped pipe" story was
> marketing). This document replaces that mental model.

## Status & how to resume (read this first)

**Done:** Milestones 1 (headless Panama streaming spike) and 2 (Conversation layer)
— a working multi-turn chat that drives `ds4` in-process via Panama, one live
session, KV-prefix reuse each turn. Sampling, think modes, UTF-8 reassembly,
cooperative interrupt, a Clikt CLI, and the Metal 4 tensor fast path (in the JVM)
all work and are verified. See §7 / §7a for detail and §10 for measured perf.

**Next (pick one):** Agent layer (§4.3 — DSML parser + tool-round loop) · first
Compose Desktop window (§4.5) · conversation persistence (`session_save_payload`) ·
speculative decode. Full list in §7a "Next steps".

**Environment (this machine):** MacBook Pro **M5 Max, 128 GB, macOS 26.5**. Temurin
**JDK 25.0.3**, Gradle **9.5.1**, Kotlin **2.3.20**, Clikt **5.0.3**. Engine repo at
`/Users/kashif/code/ai/ds4` (clone of `antirez/ds4`); model `ds4flash.gguf` →
DeepSeek-V4-Flash IQ2 (~82 GB).

**Build & run:** see [README.md](README.md). TL;DR: just `./run.sh` (plain-`java`
launcher, best for the interactive REPL; it builds the dylib + classpath as needed) or
`./gradlew run`.

**Local ds4 change ET4 depends on** (not upstream, kashif isn't a committer): a single
`MTLLanguageVersion4_0` pin in `ds4_metal.m` (perf-only — the JVM tensor fast path; ET4
runs without it). The `libds4.dylib` is built by `build-libds4.sh` from ds4's objects,
so the **ds4 Makefile stays pristine**. Canonical diff:
[`ds4-patches/ds4-et4-local.patch`](ds4-patches/ds4-et4-local.patch); git-merge guidance
in `../ds4/ET4_PATCHES.md`. Re-apply / rebuild after pulling upstream ds4.

**Caveats for a fresh session:** `et4/` is **not yet a git repo** (consider
`git init`). The ds4 engine lock is one-process (`/tmp/ds4.lock`) — kill any stale
ET4/ds4 before benchmarking. Run from the ds4 checkout (Metal shader CWD, §6).

## 1. Goal

A **single-user, local** application that:

- Embeds the `ds4` engine and exploits its **stateful session model** instead of
  resending full chat history each turn (that pattern is an artifact of
  stateless multi-user servers — we deliberately do not carry it forward).
- Has an **efficient, native-looking UI** — not Electron, not a React TUI.
- Can be extended into complex apps via **KOOG-style agent graphs**.
- Is an **R&D / educational** project. Author's background is JVM server apps;
  learning Panama FFI, Metal, and the C engine internals is a feature, not a bug.

**Constraints fixed by the author:**

- **Transport:** Panama FFI (`java.lang.foreign`) — interesting and educational,
  *use it, but don't force it*.
- **Typography:** proportional prose, mono for code only.

## 2. The one decision that drives everything

**Embed the engine in-process via Panama and keep one long-lived `ds4_session`
per conversation.**

Every finding from the `ds4` source review points the same way:

- A `ds4_session` *is* the conversation — a mutable KV-cache timeline
  (`ds4.h:11-17`).
- `ds4_session_sync()` reuses the common prefix and prefills **only the new
  suffix** (`ds4.h:246-249`).
- The CLI already proves the minimal loop: one session alive across turns, append
  tokens to a transcript, `sync → sample → eval → detokenize → fflush`, never
  recompute history (`ds4_cli.c:1074-1211`).
- The C ABI is opaque-pointer-based, no C++, with callbacks for progress/cancel —
  ideal for `java.lang.foreign`.

## 3. Why not ds4-server

`ds4-server` does **not** re-*evaluate* history — `ds4_session_sync()` already
reuses the KV prefix (`ds4_server.c:9911-9912, 10168`). But it pays a per-request
tax that a single-user host deletes entirely:

| Server does | Embedded host skips |
|---|---|
| Re-**tokenizes** full history text every request (`ds4_tokenize_rendered_chat`, lines 2781/2991/3931) — O(history) | Tokenize only the new user turn |
| SHA1-keyed disk KV checkpoints, LRU evict, reload (`8220-8256`) | One resident session, no disk round-trips |
| Tool-call-ID ↔ wire-ID LRU map (`7711, 7751-7799`) | History is local; no ID bridging |
| Worker queue + job handoff serializing a *shared* session (`10924-10964`) | Direct call on your own session |
| HTTP / JSON / SSE framing | In-process callbacks |
| OpenAI/Anthropic-compat translation (4 request parsers, DSML↔JSON bridge) | Speak DSML natively |

The server's machinery exists to make *one shared session safe for many stateless
clients*. A single-user app inverts every one of those assumptions, so embedding
is not just faster — it is structurally simpler. Keep `ds4-server` only as a
reference for the DSML↔JSON mapping if API compatibility is ever wanted.

## 4. Layering (Kotlin)

```
┌─────────────────────────────────────────────────────────┐
│  UI            Compose Desktop — proportional prose,      │
│                mono for code; token stream → StateFlow    │
├─────────────────────────────────────────────────────────┤
│  Graph         KOOG-style agent graphs (nodes = LLM turn, │
│                tool, branch, map); the extensibility seam  │
├─────────────────────────────────────────────────────────┤
│  Agent         DSML parser (port of the state machine) +  │
│                tool registry + tool-round loop            │
├─────────────────────────────────────────────────────────┤
│  Conversation  one Session per chat; transcript + sync;   │
│                save/load via session_save_payload         │
├─────────────────────────────────────────────────────────┤
│  FFI           Panama bindings to libds4.dylib            │
│                (Arena, MethodHandles, upcall stubs)       │
└─────────────────────────────────────────────────────────┘
```

### 4.1 FFI layer

Bind ~70 `ds4_*` functions. Non-trivial parts:

- `char *err, size_t errlen` out-params → confined `Arena` segments.
- Progress/cancel callbacks → Panama **upcall stubs** (`ds4_session_set_progress`,
  `ds4_session_set_cancel`) marshalling into Kotlin lambdas.
- `ds4_token_text` returns a malloc'd buffer the caller must `free`.

> **⚠ Known issue — must fix before multi-conversation (from the milestone-2 code
> review).** The current `Ds4.Conversation` routes the cancel and progress upcalls
> through **process-global `@Volatile` state** in the companion object
> (`activeCancel`, `progressEnabled`), set per-turn / per-conversation. That is fine
> for one active chat, but it directly contradicts the design's own goal of
> **parallel chats = parallel sessions** (§6 gotcha 2, §4.4 graph nodes): two
> concurrent `Conversation`s clobber each other's state — `interrupt()` gets wired to
> the wrong `interrupted` flag (silent no-op), and one turn's `finally` nulling
> `activeCancel` permanently disables a still-running turn's cancellation; progress
> likewise follows whichever conversation initialised last.
> **Fix:** make it per-instance by passing the `Conversation` through the upcall's
> `ud` (`void*`) argument — the canonical Panama mechanism — via an Arena-scoped
> handle table (e.g. an `int`/`long` key → `Conversation` map, key passed as `ud`),
> then delete the statics. This is an architecture change, best done when building
> the Agent/Compose multi-conversation layer rather than retrofitted now.

### 4.2 Conversation layer

Mirror `ds4_cli.c` exactly: hold the `ds4_session`, an append-only token
transcript, call `ds4_session_sync` each turn. This is where the resend-history
pattern is **deleted** — we only ever hand ds4 new tokens. Use
`ds4_session_save_payload` / `load_payload` (`ds4.h:317-318`) to persist and
restore conversations instantly. (The CLI never uses these — greenfield for us.)

**Per-turn loop (from `ds4_cli.c:1074-1211`):**

1. Append user message tokens to the transcript.
2. Append the assistant prefix (think-mode aware).
3. `ds4_session_sync(session, transcript)` — reuses cached prefix, prefills only
   the new suffix (`ds4_session_common_prefix` decides what's reusable).
4. Per-token: `sample → eval` (or `eval_speculative_argmax` at temp 0) →
   `ds4_token_text` → emit → check EOS (`ds4_token_eos`).
5. On interrupt with zero tokens: roll back transcript + `ds4_session_invalidate`.
   On interrupt mid-stream: keep tokens, append EOS.
6. Buffer up to 16 bytes for partial UTF-8 across token boundaries.

**Sampling defaults:** temp `1.0`, top_p `1.0`, min_p `0.05`, seed
`time ^ pid << 32 ^ clock`.

### 4.3 Agent layer

Port the DSML state machine (`ds4_agent.c:1437-1548`). Wire format (full-width
`｜` = U+FF5C, a single trained vocab token — parse the *token stream*, not raw
characters, fed incrementally):

```
<｜DSML｜tool_calls>
  <｜DSML｜invoke name="read">
    <｜DSML｜parameter name="path" string="true">file.txt</｜DSML｜parameter>
  </｜DSML｜invoke>
</｜DSML｜tool_calls>
```

- `string="true"` = raw text (only the close tag escaped); `string="false"` = JSON
  literal.
- **Tool-round loop keeps the same session alive** (`ds4_agent.c:7530-7849`):
  detect tool call → append EOS → run tool → append result as a `"tool"` role
  message → `sync` the new suffix → continue generation.
- Built-in tools dispatch through a flat table of 11 (`7038-7096`:
  read/more/write/list/edit/search/google_search/visit_page/bash/bash_status/
  bash_stop). In Kotlin model this as an **interface + registry** so the graph
  layer can inject its own tools.
- Cancellation flows through `worker_should_interrupt` / `ds4_session_set_cancel`.

### 4.4 Graph layer

KOOG models agents as graphs of typed nodes/edges. The ds4 agent loop is a
*special case* of one graph (LLM-node ↔ tool-node cycle). Build the graph engine
on top of the Conversation + Agent layers so a "node" runs a turn against a
session, and complex apps compose nodes. This is the long-term extensibility goal.

### 4.5 UI layer

**Compose Multiplatform Desktop** — Skia-rendered (not OS-native widgets, but not
Electron/web either), single Kotlin codebase, natural fit for streaming tokens
into a `StateFlow`. It is JVM-hosted (the old doc's "native ARM64 machine code"
claim was false — but the reframed goal only requires *native-looking*, not native
machine code). The FFI/Conversation/Agent layers are UI-agnostic and would survive
a later swap to a true OS-native (e.g. SwiftUI) front-end.

Typography: proportional prose for chat, monospace only for code blocks.

## 5. Building the shared library (no ds4 change)

ds4 upstream only links executables, but ET4's `libds4.dylib` needs **no ds4 edit** —
the normal ds4 build already produces the core engine objects, and ET4 links *those*.
`et4/build-libds4.sh` does `make -C ds4 ds4.o ds4_distributed.o ds4_ssd.o ds4_metal.o`
(Darwin `CORE_OBJS`) then:

```sh
cc -dynamiclib -install_name @rpath/libds4.dylib -o native/libds4.dylib \
   <ds4>/ds4.o <ds4>/ds4_distributed.o <ds4>/ds4_ssd.o <ds4>/ds4_metal.o \
   -lm -pthread -framework Foundation -framework Metal
```

Notes: the engine API lives in those four objects; CLI/server/agent objects are *not*
linked in. **Do not** add `-fvisibility=hidden` — the `ds4_*` functions carry no
visibility attributes, so it would export *nothing*; default visibility exports exactly
the public API. No `-fPIC` needed (clang/arm64/macOS is PIC by default).
(Originally a Makefile target; moved into ET4 so the cloned ds4 stays pristine — the
only remaining ds4 source change is the MSL pin, §6 item 6 / `../ds4/ET4_PATCHES.md`.)

## 6. Gotchas (verified against source)

1. **One engine per process.** `ds4_engine_open` takes an exclusive `flock` on
   `/tmp/ds4.lock` (`ds4.c:21877-21921`, overridable via `DS4_LOCK_FILE`). Fine for
   a desktop app — open once at startup, multiplex multiple sessions under it.
2. **Session is single-threaded.** Each `ds4_session` must be touched by one thread
   at a time. Pin each conversation to a dedicated dispatcher; parallel chats =
   parallel sessions, never shared.
3. **Metal needs no main thread.** No `NSApplication` / `dispatch_async`; compute
   submits from any thread (`ds4_metal.m`). Inference runs on a background
   coroutine and streams to Compose's UI thread cleanly — no AppKit run-loop
   entanglement.
4. **SIGINT.** The CLI installs a `SIGINT` handler; the *engine* does not. Don't
   replicate that in-library — drive cancellation through `ds4_session_set_cancel`
   from the UI's Stop button.
5. **Model is mmap'd** (~82 GB mapped for the current IQ2 quant via `MAP_SHARED` on
   Metal — measured at startup). Pages count against process RSS; size the machine
   accordingly. `ds4flash.gguf` is a symlink — resolve/ship it correctly in any app
   bundle.
6. **Metal shader sources are loaded at runtime** from `metal/*.metal` relative to
   the process working directory (`ds4_metal.m:2757-2814`), each overridable by a
   `DS4_METAL_*_SOURCE` env var, but there is **no single base-dir override**. The
   embedded host must therefore ship the `metal/` source tree and either run with it
   on the CWD or set every override var. (In the spike we set the Gradle `run`
   task's `workingDir` to the ds4 checkout.) **Metal 4 tensor fast path needs an
   explicit shader language version when hosted by the JVM.** On M5/M6/A19/A20 ds4
   uses a Metal 4 tensor-ops (Neural Accelerator) fast path, gated by a runtime
   shader probe (`ds4_metal.m:1610`). The runtime Metal compiler defaults its
   language version to the macOS SDK the *host executable* was linked against —
   native ds4 binaries (SDK 26) default to MSL 4.0 and the probe passes, but
   Temurin's `java` is linked against a pre-26 SDK, so it defaulted to an older MSL
   where `mpp::tensor_ops`/`dextents` are undeclared and the probe failed — leaving
   the JVM host on legacy kernels. Fix: pin `options.languageVersion =
   MTLLanguageVersion4_0` in both the probe and the kernel-library compile
   (`ds4_metal.m`, guarded by `@available(macOS 26.0)`), so the fast path works for
   any FFI embedder regardless of its linked SDK. Measured effect on M5 Max (clean
   `ds4-bench` A/B): the tensor path is a **prefill accelerator (~+10–19%)** and
   **decode-neutral-to-slightly-slower (~−3–8%)** — it helps batched prefill, not
   bandwidth-bound single-token decode. Toggle with `DS4_METAL_DISABLE_METAL4=1`.

## 7. First milestone (de-risk spike) — ✅ DONE

A headless Kotlin "hello, streaming" against `libds4.dylib`. **Implemented and
working** — code lives in this directory (`build.gradle.kts`,
`src/main/kotlin/ai/et4/{Ds4,Main}.kt`). Toolchain: Temurin 25.0.3, Gradle 9.5.1,
Kotlin 2.3.20, `--enable-native-access=ALL-UNNAMED` wired into the `run` task.

What it does and proved:

1. `build-libds4.sh` links `libds4.dylib` from ds4's core objects (no ds4 Makefile
   change; see §5).
2. Panama: load the dylib → smoke downcall (`ds4_backend_name` → `"metal"`) → open
   engine (zeroed 184-byte `ds4_engine_options`, `model_path`/`backend`/`n_threads`
   poked at verified offsets) → `ds4_session_create` → `ds4_encode_chat_prompt` →
   `ds4_session_sync` (prefill, with an **upcall** progress stub installed) → greedy
   loop `ds4_session_argmax → ds4_session_eval → ds4_token_text → free`, stop on
   `ds4_token_eos`.

Verified output: `model = DeepSeek V4 Flash | vocab = 129280`, prompt "Say hello in
one short sentence." → "Hello! How can I assist you today?", clean EOS stop.

This de-risked all three hard things — dylib build, struct/err marshalling, and
upcall stubs — plus surfaced gotcha §6 item 6 (Metal sources / working directory).

## 7a. Milestone 2 — Conversation layer ✅ DONE

The Conversation layer (§4.2) is implemented in `Ds4.kt` (`Ds4.Conversation`) and
driven by a Clikt CLI in `Main.kt`. It holds ONE session and an append-only
`ds4_tokens` transcript: each turn appends the user message + assistant prefix
(`ds4_chat_append_message` / `..._assistant_prefix`), calls `ds4_session_sync`
(suffix-only prefill), then samples (`ds4_session_sample`, or greedy `argmax`),
evals, accumulates generated tokens, and closes the turn with EOS. Includes
sampling options, think modes, UTF-8 reassembly across token boundaries, and
cooperative interrupt with zero-token rollback (`ds4_session_invalidate`).

Verified multi-turn memory: "My name is Kashif and I like sailing." → later "What
is my name and what do I like?" → "Your name is Kashif, and you like sailing." The
prefill progress upcall confirmed KV reuse — turn 2 prefilled only the ~14-token
suffix (54/68 cached), never the full history.

### Next steps

- **Per-instance cancel/progress state** (must precede multi-conversation) — replace
  the global statics with upcall `ud`-passed instances. See the ⚠ note in §4.1.
- Speculative decode for temp=0 (`ds4_session_eval_speculative_argmax`).
- Conversation persistence via `ds4_session_save_payload` / `load_payload`.
- The Agent layer (§4.3): port the DSML parser + tool-round loop.
- Stream tokens into a `StateFlow` behind the first Compose Desktop window (§4.5).

### Smaller cleanups from the milestone-2 review — ✅ applied

All ET4-side (no ds4 changes), fixed after the review:

- `Ds4.kt` — `ds4_session_sync` failure now rolls back the transcript before throwing
  (symmetric with the interrupt path), so a retry sees a clean prefix.
- `Ds4.kt` — `tokenBytes` always frees the malloc'd buffer, even for empty token text.
- `run.sh` — dropped the `find -newer` staleness gate; always runs `gradlew installDist`
  (Gradle's content-based up-to-date check is fast and correct across branch/dep changes).
- `Ds4.kt` — `Utf8Streamer` now wraps a reused `CharsetDecoder` (standard UTF-8, less
  garbage) instead of a hand-rolled byte classifier.
- `Ds4.kt` — struct access goes through asserted `MemoryLayout`s (`OPTIONS_LAYOUT`,
  `TOKENS_LAYOUT`) with named-field offsets instead of magic literals.
- `Ds4.kt` — removed the unused `BOOL` alias; hoisted `ERR_LEN`; dropped redundant
  `err.reinterpret(256)`.

## 8. Effort estimate (rough)

| Task | Effort |
|---|---|
| Build `libds4.dylib` | 1–2 days |
| Panama FFI bindings (~70–80 functions, struct layouts) | 2–3 days |
| JVM integration (callback marshalling, Arena lifetime, session threading) | 3–5 days |
| Correctness validation vs. CLI output + benchmarking | 5+ days |

~2–3 weeks to a production-quality binding + working desktop app, assuming Metal/FFI
ramp-up along the way.

## 9. Open questions

- KOOG interop vs. a from-scratch minimal graph engine — evaluate after milestone 1.
- Conversation persistence format: rely solely on `session_save_payload`, or also
  keep a human-readable transcript log alongside?
- Multi-conversation memory budget: how many resident sessions before paging to
  disk (the engine's KV store does this for the server; we may want a simpler
  in-app policy).

## 10. Performance & runtime behavior (measured this session)

All on the M5 Max / 128 GB / macOS 26.5, IQ2 Flash, via the stock `ds4-bench`
(`speed-bench/promessi_sposi.txt`, `--gen-tokens 128`). These are the ground truth
for "are we running optimally" and a baseline for future regressions.

**Reference (ds4 README, M5 Max, `--ctx 32768 --nothink`, greedy, `-n 256`):**
short ≈ 87 t/s prefill / 34 t/s gen; ~11.7k-token ≈ 463 t/s prefill / 26 t/s gen.
ET4 (same engine) hits these — we are at spec.

**Metal 4 tensor path A/B** (clean `ds4-bench`, `DS4_METAL_DISABLE_METAL4=1` for
legacy): it is a **prefill accelerator (~+10–19%)** and **decode-neutral-to-slightly-
slower (~−3–8%)** — big batched matmuls benefit, bandwidth-bound single-token decode
does not. ds4 enables it by default on M5; ET4 gets it too thanks to the
`MTLLanguageVersion4_0` patch (§6 item 6). Worth keeping on for ET4's prefill-heavy
design (suffix re-prefill each turn, agent tool outputs). Per-frontier (gen t/s):
legacy 37.7/31.8/30.7/31.0 vs tensor 34.5/30.1/30.0/29.8 at ctx 2k/4k/6k/8k; prefill
legacy 357/330/315/296 vs tensor 424/359/353/349.

**Power:** battery ≈ AC for short GPU runs (Low Power Mode off) — no throttling
observed; no need to stay plugged in for inference.

**Memory accounting (why Activity Monitor shows ~4.5 GB, not 82 GB):** the model is
`mmap`'d read-only (`r--/r-x SM=SHM`, ~80.8 GB virtual). Activity Monitor's per-
process "Memory" = `phys_footprint`, which **excludes clean file-backed pages**; it
shows only the JVM heap + ds4's dirty/anonymous scratch (~4.5 GB). The 80 GB lives
in the system-wide **"Cached Files"** (and is GPU-resident). Verify with
`footprint <pid>` / `vmmap <pid> | grep gguf`.

**Startup & caching:** `mmap` is lazy — no read/copy and (because the GGUF is used
in-place) no dequantize/repack at load, so "opening" the model is ~instant (~13 ms
metadata via `--inspect`). The only real cost is **Metal residency** (faulting/wiring
the weight pages): **~0.3–0.45 s warm** (pages already in the page cache) vs **"tens
of seconds" cold** (first run after reboot / after eviction — reads 80 GB from SSD,
once). A full warm ET4 launch measured **~1.0 s** total (residency ~0.34 s + JVM
start + Metal device init + shader-library compile). The model stays warm in the
page cache across runs until memory pressure evicts it.

**Implication for the app:** make the real ET4 a **long-lived host** (the Compose
window / a daemon) so JVM + Metal init + warm residency are paid **once**, not per
turn. The `run.sh`/CLI path re-pays ~1 s each invocation — fine for dev, wrong for
the product.
