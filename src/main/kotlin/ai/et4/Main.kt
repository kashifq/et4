package ai.et4

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.float
import com.github.ajalt.clikt.parameters.types.int
import java.nio.file.Path

/**
 * ET4 headless entry point — a multi-turn chat host over the ds4 engine via Panama.
 *
 *   ./gradlew run                                          # FFI smoke test (no model)
 *   ./gradlew run --args="--model=../ds4/ds4flash.gguf"    # interactive multi-turn chat
 *   ./gradlew run --args="--model=... --prompt='hi'"       # single turn, then exit
 *   ./gradlew run --args="--model=... --think=high --temp=0.7 --max=512"
 *
 * Multi-turn keeps ONE session alive and appends each turn to a growing transcript;
 * ds4_session_sync reuses the KV prefix, so history is never re-tokenised or recomputed.
 */
class Et4Command : CliktCommand() {

    override fun help(context: Context) =
        "ET4 — headless local chat host over the ds4 engine (Panama FFI)."

    private val model by option(
        "--model",
        help = "Path to the .gguf model (else the et4.model property). Omit both for an FFI-only smoke test.",
    )
    private val prompt by option(
        "--prompt",
        help = "Single user turn; runs once then exits. Omit for an interactive chat loop.",
    )
    private val system by option("--system", help = "System prompt.")
        .default("You are a helpful assistant.")
    private val temp by option("--temp", help = "Sampling temperature.").float().default(1.0f)
    private val max by option("--max", help = "Max tokens per turn.").int().default(1024)
    private val ctx by option("--ctx", help = "Context window size.").int().default(8192)
    private val think by option("--think", help = "Thinking effort.")
        .choice("none", "high", "max").default("none")
    private val greedy by option("--greedy", help = "Greedy decode (argmax) instead of sampling.").flag()
    private val progress by option("--progress", help = "Show prefill progress on stderr (off by default).").flag()
    private val lib by option(
        "--lib", envvar = "DS4_LIB",
        help = "Path to libds4.dylib (else the et4.lib property).",
    )

    override fun run() {
        val libArg = lib ?: System.getProperty("et4.lib")
            ?: error("No libds4.dylib path — pass --lib, set DS4_LIB, or et4.lib in gradle.properties")
        val libPath = Path.of(libArg)
        require(libPath.toFile().exists()) {
            "libds4.dylib not found at $libPath — build it with: make -C /Users/kashif/code/ai/ds4 libds4.dylib"
        }

        val ds4 = Ds4(libPath)
        echo("FFI ok — ds4_backend_name(METAL) = \"${ds4.backendName(0)}\"")

        val modelPath = (model ?: System.getProperty("et4.model"))?.takeIf { it.isNotBlank() } ?: run {
            echo("No model (--model flag or et4.model property); ran the FFI smoke test only.")
            return
        }

        val opts = GenOptions(
            temperature = temp,
            maxTokens = max,
            greedy = greedy,
            showProgress = progress,
            thinkMode = when (think) {
                "high" -> Ds4.THINK_HIGH
                "max" -> Ds4.THINK_MAX
                else -> Ds4.THINK_NONE
            },
        )

        ds4.openEngine(modelPath).use { engine ->
            echo("model = ${engine.modelName()}  |  vocab = ${engine.vocabSize()}")
            engine.newConversation(ctx, system, opts).use { conv ->
                val single = prompt
                if (single != null) {
                    runTurn(conv, single)
                } else {
                    echo("\nMulti-turn chat — one persistent session, KV prefix reused each turn.")
                    echo("Type your message; '/exit' or Ctrl-D to quit.\n")
                    while (true) {
                        print("you> "); System.out.flush()
                        val line = readlnOrNull() ?: break
                        if (line.trim() == "/exit") break
                        if (line.isBlank()) continue
                        runTurn(conv, line)
                    }
                }
            }
        }
    }

    private fun runTurn(conv: Ds4.Conversation, text: String) {
        print("\nassistant> "); System.out.flush()
        val started = System.nanoTime()
        val result = conv.turn(text) { piece ->
            print(piece); System.out.flush()
        }
        val secs = (System.nanoTime() - started) / 1e9
        val rate = if (secs > 0) result.tokens / secs else 0.0
        val note = if (result.interrupted) " [interrupted]" else ""
        System.err.printf("%n  (%d tokens, %.1f tok/s)%s%n", result.tokens, rate, note)
        println()
    }
}

fun main(args: Array<String>) = Et4Command().main(args)
