package ai.et4

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Panama (java.lang.foreign) binding to the ds4 engine C API (ds4.h), plus a
 * [Conversation] layer that mirrors ds4_cli.c's run_chat_turn: ONE live session,
 * a growing token transcript appended each turn, and ds4_session_sync() reusing
 * the KV prefix so only the new suffix is ever prefilled — no resend-history.
 *
 * Layouts verified against ds4.h + a compiled offsetof() probe:
 *   ds4_engine_options : 184 bytes (model_path@0, backend@16, n_threads@20)
 *   ds4_tokens         : 16 bytes  (int* v@0, int len@8, int cap@12)
 *   enums              : 4 bytes   (backend METAL=0; think NONE=0/HIGH=1/MAX=2)
 */
class Ds4(libPath: Path) {

    private val linker = Linker.nativeLinker()
    private val lookup = SymbolLookup.libraryLookup(libPath, Arena.global())

    private fun handle(name: String, desc: FunctionDescriptor): MethodHandle =
        linker.downcallHandle(
            lookup.find(name).orElseThrow { RuntimeException("ds4: symbol not found: $name") },
            desc,
        )

    private val ADDRESS = ValueLayout.ADDRESS
    private val INT = ValueLayout.JAVA_INT
    private val LONG = ValueLayout.JAVA_LONG
    private val FLOAT = ValueLayout.JAVA_FLOAT
    private val BYTE = ValueLayout.JAVA_BYTE

    // Struct layouts — the JVM computes the offsets and we assert the total size against
    // the C ABI (verified with a compiled offsetof() probe), so a future ds4.h field/padding
    // change is caught here at startup instead of silently corrupting memory.
    private val OPTIONS_LAYOUT = MemoryLayout.structLayout(
        ADDRESS.withName("model_path"),  // @0
        ADDRESS.withName("mtp_path"),    // @8
        INT.withName("backend"),         // @16  (ds4_backend enum)
        INT.withName("n_threads"),       // @20
        MemoryLayout.paddingLayout(160), // remaining ds4_engine_options fields; zero-init is correct
    ).also { check(it.byteSize() == 184L) { "ds4_engine_options size drift: ${it.byteSize()}" } }
    private val TOKENS_LAYOUT = MemoryLayout.structLayout(
        ADDRESS.withName("v"),  // @0
        INT.withName("len"),    // @8
        INT.withName("cap"),    // @12
    ).also { check(it.byteSize() == 16L) { "ds4_tokens size drift: ${it.byteSize()}" } }
    private val OPT_MODEL_PATH = OPTIONS_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("model_path"))
    private val OPT_BACKEND = OPTIONS_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("backend"))
    private val OPT_N_THREADS = OPTIONS_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("n_threads"))
    private val TOK_LEN = TOKENS_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("len"))

    // --- engine ---
    private val hEngineOpen = handle("ds4_engine_open", FunctionDescriptor.of(INT, ADDRESS, ADDRESS))
    private val hEngineClose = handle("ds4_engine_close", FunctionDescriptor.ofVoid(ADDRESS))
    private val hEngineModelName = handle("ds4_engine_model_name", FunctionDescriptor.of(ADDRESS, ADDRESS))
    private val hEngineVocabSize = handle("ds4_engine_vocab_size", FunctionDescriptor.of(INT, ADDRESS))
    private val hBackendName = handle("ds4_backend_name", FunctionDescriptor.of(ADDRESS, INT))

    // --- chat transcript encoding ---
    private val hChatBegin = handle("ds4_chat_begin", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS))
    private val hChatAppendMessage =
        handle("ds4_chat_append_message", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS))
    private val hChatAppendAssistantPrefix =
        handle("ds4_chat_append_assistant_prefix", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, INT))
    private val hTokensPush = handle("ds4_tokens_push", FunctionDescriptor.ofVoid(ADDRESS, INT))
    private val hTokensFree = handle("ds4_tokens_free", FunctionDescriptor.ofVoid(ADDRESS))
    private val hTokenText = handle("ds4_token_text", FunctionDescriptor.of(ADDRESS, ADDRESS, INT, ADDRESS))
    private val hTokenEos = handle("ds4_token_eos", FunctionDescriptor.of(INT, ADDRESS))

    // --- session ---
    private val hSessionCreate = handle("ds4_session_create", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, INT))
    private val hSessionFree = handle("ds4_session_free", FunctionDescriptor.ofVoid(ADDRESS))
    private val hSessionSync = handle("ds4_session_sync", FunctionDescriptor.of(INT, ADDRESS, ADDRESS, ADDRESS, LONG))
    private val hSessionArgmax = handle("ds4_session_argmax", FunctionDescriptor.of(INT, ADDRESS))
    private val hSessionSample =
        handle("ds4_session_sample", FunctionDescriptor.of(INT, ADDRESS, FLOAT, INT, FLOAT, FLOAT, ADDRESS))
    private val hSessionEval = handle("ds4_session_eval", FunctionDescriptor.of(INT, ADDRESS, INT, ADDRESS, LONG))
    private val hSessionInvalidate = handle("ds4_session_invalidate", FunctionDescriptor.ofVoid(ADDRESS))
    private val hSessionSetProgress =
        handle("ds4_session_set_progress", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS))
    private val hSessionSetCancel =
        handle("ds4_session_set_cancel", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS))

    // libc free() — ds4_token_text returns a malloc'd buffer the caller must free.
    private val hFree = linker.downcallHandle(
        linker.defaultLookup().find("free").orElseThrow(),
        FunctionDescriptor.ofVoid(ADDRESS),
    )

    /** Smoke test: pure downcall + C-string return, no model required. */
    fun backendName(backend: Int): String = cString(hBackendName.invoke(backend) as MemorySegment)

    fun openEngine(modelPath: String, backend: Int = 0, nThreads: Int = 0): Engine {
        Arena.ofConfined().use { a ->
            val opts = a.allocate(OPTIONS_LAYOUT) // zero-initialised ds4_engine_options
            opts.set(ADDRESS, OPT_MODEL_PATH, a.allocateFrom(modelPath))
            opts.set(INT, OPT_BACKEND, backend)
            opts.set(INT, OPT_N_THREADS, nThreads)
            val out = a.allocate(ADDRESS)
            val rc = hEngineOpen.invoke(out, opts) as Int
            if (rc != 0) error("ds4_engine_open failed (rc=$rc) for $modelPath")
            return Engine(out.get(ADDRESS, 0L))
        }
    }

    inner class Engine(val ptr: MemorySegment) : AutoCloseable {
        fun modelName(): String = cString(hEngineModelName.invoke(ptr) as MemorySegment)
        fun vocabSize(): Int = hEngineVocabSize.invoke(ptr) as Int
        fun eosToken(): Int = hTokenEos.invoke(ptr) as Int

        fun newConversation(ctx: Int, system: String, opts: GenOptions = GenOptions()): Conversation =
            Conversation(this, ctx, system, opts)

        override fun close() {
            hEngineClose.invoke(ptr)
        }
    }

    /** One chat thread: a persistent session + an append-only token transcript. */
    inner class Conversation(
        private val engine: Engine,
        ctx: Int,
        system: String,
        private val opts: GenOptions,
    ) : AutoCloseable {

        // Lives for the whole conversation: holds the transcript struct, RNG, cancel ud.
        private val arena = Arena.ofShared()
        private val session: MemorySegment
        private val transcript = arena.allocate(TOKENS_LAYOUT) // ds4_tokens, zeroed
        private val rng = arena.allocate(LONG)
        private val eos = engine.eosToken()
        private val interrupted = AtomicBoolean(false)

        init {
            val out = arena.allocate(ADDRESS)
            val rc = hSessionCreate.invoke(out, engine.ptr, ctx) as Int
            if (rc != 0) error("ds4_session_create failed (rc=$rc, ctx=$ctx)")
            session = out.get(ADDRESS, 0L)

            hChatBegin.invoke(engine.ptr, transcript)
            if (system.isNotEmpty()) appendMessage("system", system)
            rng.set(LONG, 0L, opts.seed())
            progressEnabled = opts.showProgress
            // Cooperative cancellation: sync() polls this during prefill; the gen loop polls it too.
            hSessionSetCancel.invoke(session, cancelStub, MemorySegment.NULL)
        }

        /** Request the current/next turn stop at the next safe boundary (e.g. a Stop button). */
        fun interrupt() = interrupted.set(true)

        /** Run one user turn, streaming assistant token text to [onToken]. */
        fun turn(userText: String, onToken: (String) -> Unit): TurnResult {
            interrupted.set(false)
            activeCancel = interrupted
            try {
                Arena.ofConfined().use { tmp ->
                    val err = tmp.allocate(ERR_LEN)
                    val lenBuf = tmp.allocate(LONG)
                    val rollbackLen = transcript.get(INT, TOK_LEN)

                    appendMessage("user", userText)
                    hChatAppendAssistantPrefix.invoke(engine.ptr, transcript, opts.thinkMode)

                    installProgress()
                    val sync = hSessionSync.invoke(session, transcript, err, ERR_LEN) as Int
                    clearProgress()
                    if (sync == SYNC_INTERRUPTED) return rollback(rollbackLen)
                    if (sync != 0) {
                        rollback(rollbackLen) // discard the half-formed turn so a retry sees a clean prefix
                        error("ds4_session_sync failed (rc=$sync): ${cString(err)}")
                    }

                    val utf8 = Utf8Streamer()
                    var produced = 0
                    while (produced < opts.maxTokens && !interrupted.get()) {
                        val tok =
                            if (opts.greedy) hSessionArgmax.invoke(session) as Int
                            else hSessionSample.invoke(session, opts.temperature, 0, opts.topP, opts.minP, rng) as Int
                        if (tok == eos) break
                        val ev = hSessionEval.invoke(session, tok, err, 256L) as Int
                        if (ev != 0) error("ds4_session_eval failed (rc=$ev): ${cString(err)}")
                        hTokensPush.invoke(transcript, tok) // accumulate so next turn's sync sees the prefix
                        val text = utf8.feed(tokenBytes(tok, lenBuf))
                        if (text.isNotEmpty()) onToken(text)
                        produced++
                    }
                    utf8.flush().let { if (it.isNotEmpty()) onToken(it) }

                    // Interrupted before emitting anything: discard this turn entirely.
                    if (interrupted.get() && produced == 0) return rollback(rollbackLen)

                    hTokensPush.invoke(transcript, eos) // close the assistant message
                    return TurnResult(produced, interrupted = interrupted.get())
                }
            } finally {
                activeCancel = null
            }
        }

        private fun rollback(toLen: Int): TurnResult {
            transcript.set(INT, TOK_LEN, toLen) // logical truncate; v/cap untouched
            hSessionInvalidate.invoke(session)
            return TurnResult(0, interrupted = true)
        }

        private fun appendMessage(role: String, content: String) {
            Arena.ofConfined().use { a ->
                hChatAppendMessage.invoke(engine.ptr, transcript, a.allocateFrom(role), a.allocateFrom(content))
            }
        }

        private fun installProgress() = hSessionSetProgress.invoke(session, progressStub, MemorySegment.NULL)
        private fun clearProgress() = hSessionSetProgress.invoke(session, MemorySegment.NULL, MemorySegment.NULL)

        private fun tokenBytes(token: Int, lenBuf: MemorySegment): ByteArray {
            val p = hTokenText.invoke(engine.ptr, token, lenBuf) as MemorySegment
            if (p.address() == 0L) return ByteArray(0)
            val len = lenBuf.get(LONG, 0L)
            // Always free the malloc'd buffer, even for empty/zero-length token text.
            val bytes = if (len > 0L) p.reinterpret(len).toArray(BYTE) else ByteArray(0)
            hFree.invoke(p)
            return bytes
        }

        override fun close() {
            hSessionSetCancel.invoke(session, MemorySegment.NULL, MemorySegment.NULL)
            hTokensFree.invoke(transcript) // frees transcript->v (engine-allocated)
            hSessionFree.invoke(session)
            arena.close()
        }
    }

    private fun cString(seg: MemorySegment): String =
        if (seg.address() == 0L) "" else seg.reinterpret(Long.MAX_VALUE).getString(0)

    companion object {
        const val THINK_NONE = 0
        const val THINK_HIGH = 1
        const val THINK_MAX = 2
        const val SYNC_INTERRUPTED = 2 // DS4_SESSION_SYNC_INTERRUPTED
        private const val ERR_LEN = 256L // size of the err char[] passed to sync/eval

        // Single active conversation drives the shared cancel/progress stubs (single-user host).
        @Volatile @JvmStatic
        private var activeCancel: AtomicBoolean? = null

        @JvmStatic
        fun onCancel(@Suppress("UNUSED_PARAMETER") ud: MemorySegment): Boolean = activeCancel?.get() ?: false

        // Prefill progress display, OFF by default (it overwrites the REPL line via \r).
        // Enable per conversation with GenOptions(showProgress = true) / the --progress flag.
        @Volatile @JvmStatic
        private var progressEnabled = false

        @JvmStatic
        fun onProgress(ud: MemorySegment, event: MemorySegment, current: Int, total: Int) {
            if (!progressEnabled) return
            val label = if (event.address() == 0L) "" else event.reinterpret(64).getString(0)
            // \u001b[2K clears the whole line, \r returns to column 0 \u2014 leaves no residue.
            System.err.print("\u001b[2K\r  $label $current/$total")
            if (total in 1..current) System.err.print("\u001b[2K\r") // wipe the line when done
            System.err.flush()
        }

        private val cancelStub: MemorySegment = run {
            val target = MethodHandles.lookup().findStatic(
                Ds4::class.java, "onCancel",
                MethodType.methodType(java.lang.Boolean.TYPE, MemorySegment::class.java),
            )
            Linker.nativeLinker().upcallStub(
                target,
                FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS),
                Arena.global(),
            )
        }

        private val progressStub: MemorySegment = run {
            val target = MethodHandles.lookup().findStatic(
                Ds4::class.java, "onProgress",
                MethodType.methodType(
                    Void.TYPE, MemorySegment::class.java, MemorySegment::class.java,
                    Integer.TYPE, Integer.TYPE,
                ),
            )
            Linker.nativeLinker().upcallStub(
                target,
                FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ),
                Arena.global(),
            )
        }
    }
}

/** Sampling/decoding options. Defaults match ds4's (DS4_DEFAULT_*) and CLI behaviour. */
data class GenOptions(
    val temperature: Float = 1.0f,
    val topP: Float = 1.0f,
    val minP: Float = 0.05f,
    val maxTokens: Int = 1024,
    val thinkMode: Int = Ds4.THINK_NONE,
    val greedy: Boolean = false,
    val showProgress: Boolean = false,
) {
    fun seed(): Long = System.nanoTime() xor (ProcessHandle.current().pid() shl 32)
}

/** Result of one [Ds4.Conversation.turn]. */
data class TurnResult(val tokens: Int, val interrupted: Boolean)

/**
 * Reassembles UTF-8 across token boundaries: ds4_token_text returns raw bytes that
 * may split a multi-byte codepoint between tokens. Wraps a stateful [CharsetDecoder]
 * (standard UTF-8 semantics, malformed → U+FFFD): [feed] decodes what it can and
 * carries any incomplete trailing bytes; [flush] drains them at end-of-stream. One
 * instance per turn (fresh decoder state).
 */
private class Utf8Streamer {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var carry = EMPTY // incomplete trailing bytes from the previous token

    fun feed(bytes: ByteArray): String {
        if (bytes.isEmpty() && carry.isEmpty()) return ""
        // Common path (no carry) wraps the token bytes directly — no copy.
        val input = if (carry.isEmpty()) ByteBuffer.wrap(bytes) else ByteBuffer.wrap(carry + bytes)
        val out = CharBuffer.allocate(input.remaining() + 1) // UTF-8 yields ≤1 char per byte
        decoder.decode(input, out, false) // endOfInput=false: leaves an incomplete tail in `input`
        carry = if (input.hasRemaining()) ByteArray(input.remaining()).also { input.get(it) } else EMPTY
        out.flip()
        return out.toString()
    }

    fun flush(): String {
        if (carry.isEmpty()) return ""
        val input = ByteBuffer.wrap(carry)
        val out = CharBuffer.allocate(carry.size + 1)
        decoder.decode(input, out, true) // endOfInput=true: leftover bytes → U+FFFD
        decoder.flush(out)
        carry = EMPTY
        out.flip()
        return out.toString()
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
