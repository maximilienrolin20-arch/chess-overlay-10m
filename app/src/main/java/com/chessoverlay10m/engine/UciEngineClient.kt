package com.chessoverlay10m.engine

import android.content.Context
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Lightweight UCI protocol client managing a local native Stockfish subprocess
 * packaged at app/src/main/jniLibs/arm64-v8a/libstockfish.so.
 */
class UciEngineClient(
    private val executableFile: File,
    private val threads: Int = 1,
    private val hashMb: Int = 32,
    private val multiPv: Int = 2,
    private val limitStrength: Boolean = true,
    private val elo: Int = 1600,
    private val defaultMovetimeMs: Int = 200,
    private val timeoutMs: Long = 5_000L
) : Closeable {

    data class ParsedInfo(
        val depth: Int?,
        val evalCp: Int?,
        val mateIn: Int?
    )

    private val lock = Any()
    private var process: Process? = null
    private var stdinWriter: BufferedWriter? = null
    private var stdoutQueue: LinkedBlockingQueue<String> = LinkedBlockingQueue()
    private var readerThread: Thread? = null

    val isRunning: Boolean
        get() = synchronized(lock) { process?.isAlive == true }

    /**
     * Spawn the native Stockfish binary and execute the UCI startup sequence.
     */
    fun start() {
        synchronized(lock) {
            if (process?.isAlive == true) {
                return
            }
            closeInternal()

            if (!executableFile.exists()) {
                throw IllegalStateException(
                    "Stockfish binary missing at ${executableFile.absolutePath}. " +
                        "Place ARM64 binary at app/src/main/jniLibs/arm64-v8a/libstockfish.so."
                )
            }
            if (!executableFile.canExecute()) {
                executableFile.setExecutable(true, true)
            }

            val queue = LinkedBlockingQueue<String>()
            val startedProcess = ProcessBuilder(executableFile.absolutePath)
                .redirectErrorStream(false)
                .start()

            process = startedProcess
            stdoutQueue = queue
            stdinWriter = BufferedWriter(OutputStreamWriter(startedProcess.outputStream, Charsets.UTF_8))

            val thread = Thread({
                try {
                    startedProcess.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            queue.offer(line.trimEnd('\r', '\n'))
                        }
                    }
                } catch (_: Exception) {
                    // Stream closed during shutdown
                } finally {
                    queue.offer(EOF_MARKER)
                }
            }, "stockfish-uci-stdout").apply {
                isDaemon = true
                start()
            }
            readerThread = thread

            try {
                sendCommandLocked("uci")
                waitForTokenLocked("uciok", timeoutMs)

                sendCommandLocked("setoption name Threads value ${threads.coerceAtLeast(1)}")
                sendCommandLocked("setoption name Hash value ${hashMb.coerceAtLeast(1)}")
                sendCommandLocked("setoption name MultiPV value ${multiPv.coerceAtLeast(1)}")
                sendCommandLocked("setoption name UCI_LimitStrength value ${if (limitStrength) "true" else "false"}")
                sendCommandLocked("setoption name UCI_Elo value ${elo.coerceIn(1320, 3190)}")

                sendCommandLocked("ucinewgame")
                sendCommandLocked("isready")
                waitForTokenLocked("readyok", timeoutMs)
            } catch (e: Exception) {
                closeInternal()
                throw e
            }
        }
    }

    /**
     * Reset engine hash tables for a new 10-minute game.
     */
    fun newGame() {
        synchronized(lock) {
            ensureStartedLocked()
            sendCommandLocked("ucinewgame")
            sendCommandLocked("isready")
            waitForTokenLocked("readyok", timeoutMs)
        }
    }

    /**
     * Evaluate a FEN string with `position fen ...` and `go movetime ...`,
     * parsing `multipv 1..N` candidate lines and `bestmove`.
     */
    fun analyze(fen: String, movetimeMs: Int = defaultMovetimeMs): EngineAnalysis {
        val cleanFen = fen.trim()
        require(cleanFen.isNotEmpty() && !cleanFen.contains('\n') && !cleanFen.contains('\r')) {
            "Invalid FEN supplied to Stockfish UCI client"
        }
        val effectiveMoveTime = movetimeMs.coerceAtLeast(10)

        synchronized(lock) {
            ensureStartedLocked()
            sendCommandLocked("isready")
            waitForTokenLocked("readyok", timeoutMs)

            sendCommandLocked("position fen $cleanFen")
            sendCommandLocked("go movetime $effectiveMoveTime")

            val deadlineMs = System.currentTimeMillis() + effectiveMoveTime + timeoutMs
            var latestDepth = 0
            var latestCp: Int? = null
            var latestMate: Int? = null
            val pvByRank = sortedMapOf<Int, PvLine>()

            while (true) {
                val line = readLineLocked(deadlineMs)

                val pvLine = parseMultiPvInfoLine(line)
                if (pvLine != null) {
                    val existing = pvByRank[pvLine.multipv]
                    if (existing == null || pvLine.depth >= existing.depth) {
                        pvByRank[pvLine.multipv] = pvLine
                    }
                    if (pvLine.multipv == 1) {
                        if (pvLine.depth > 0) {
                            latestDepth = pvLine.depth
                        }
                        latestCp = pvLine.evalCp
                        latestMate = pvLine.mateIn
                    }
                    continue
                }

                val info = parseInfoLine(line)
                if (info != null) {
                    if (info.depth != null) {
                        latestDepth = info.depth
                    }
                    latestCp = info.evalCp
                    latestMate = info.mateIn
                    continue
                }

                val bestPair = parseBestMoveLine(line)
                if (bestPair != null) {
                    val primaryMove = bestPair.first
                    if (!primaryMove.isNullOrBlank() && !pvByRank.containsKey(1)) {
                        pvByRank[1] = PvLine(
                            multipv = 1,
                            move = primaryMove,
                            ponder = bestPair.second,
                            evalCp = latestCp,
                            mateIn = latestMate,
                            depth = latestDepth
                        )
                    }
                    return EngineAnalysis(
                        bestMove = primaryMove,
                        ponder = bestPair.second,
                        evalCp = latestCp,
                        mateIn = latestMate,
                        depth = latestDepth,
                        multiPvLines = pvByRank.values.toList()
                    )
                }
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            closeInternal()
        }
    }

    private fun ensureStartedLocked() {
        if (process?.isAlive != true) {
            start()
        }
    }

    private fun sendCommandLocked(command: String) {
        val writer = stdinWriter ?: throw IllegalStateException("Stockfish stdin is not open")
        writer.write(command)
        writer.write("\n")
        writer.flush()
    }

    private fun readLineLocked(deadlineMs: Long): String {
        val remaining = deadlineMs - System.currentTimeMillis()
        if (remaining <= 0L) {
            throw IllegalStateException("Timed out waiting for Stockfish UCI output")
        }
        val line = stdoutQueue.poll(remaining, TimeUnit.MILLISECONDS)
            ?: throw IllegalStateException("Timed out waiting for Stockfish UCI output")
        if (line == EOF_MARKER) {
            throw IllegalStateException("Stockfish process exited unexpectedly")
        }
        return line
    }

    private fun waitForTokenLocked(expectedPrefix: String, waitMs: Long): String {
        val deadline = System.currentTimeMillis() + waitMs
        while (true) {
            val line = readLineLocked(deadline).trim()
            if (line == expectedPrefix || line.startsWith("$expectedPrefix ")) {
                return line
            }
        }
    }

    private fun closeInternal() {
        val proc = process
        process = null
        val writer = stdinWriter
        stdinWriter = null
        readerThread = null

        if (proc != null) {
            try {
                if (proc.isAlive && writer != null) {
                    writer.write("quit\n")
                    writer.flush()
                    proc.waitFor(1_200L, TimeUnit.MILLISECONDS)
                }
            } catch (_: Exception) {
                // Fallback to forced kill below
            } finally {
                if (proc.isAlive) {
                    proc.destroyForcibly()
                    try {
                        proc.waitFor(800L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
                try {
                    writer?.close()
                } catch (_: Exception) {
                }
                try {
                    proc.inputStream.close()
                } catch (_: Exception) {
                }
                try {
                    proc.errorStream.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        private const val EOF_MARKER = "\u0000__UCI_EOF__\u0000"
        const val JNI_BINARY_NAME = "libstockfish.so"

        /**
         * Locate or extract the Stockfish ARM64 executable so it can be launched via ProcessBuilder.
         */
        fun resolveStockfishExecutable(context: Context): File {
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            val nativeBin = File(nativeDir, JNI_BINARY_NAME)
            if (nativeBin.exists() && nativeBin.length() > 0L) {
                if (!nativeBin.canExecute()) {
                    nativeBin.setExecutable(true, true)
                }
                return nativeBin
            }

            // Fallback extraction from APK zip (lib/arm64-v8a/libstockfish.so) or assets/libstockfish.so
            val extractedTarget = File(context.codeCacheDir, JNI_BINARY_NAME)
            if (extractedTarget.exists() && extractedTarget.length() > 0L && extractedTarget.canExecute()) {
                return extractedTarget
            }

            if (extractFromApkZip(context, extractedTarget) || extractFromAssets(context, extractedTarget)) {
                extractedTarget.setExecutable(true, true)
                return extractedTarget
            }

            // Return canonical nativeLibraryDir path so callers get a clear diagnostic message
            return nativeBin
        }

        fun isBinaryAvailable(context: Context): Boolean {
            val file = resolveStockfishExecutable(context)
            return file.exists() && file.length() > 0L
        }

        private fun extractFromApkZip(context: Context, destination: File): Boolean {
            val apkPath = context.applicationInfo.sourceDir ?: return false
            return try {
                ZipFile(apkPath).use { zip ->
                    val entry = zip.getEntry("lib/arm64-v8a/$JNI_BINARY_NAME") ?: return false
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(destination).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun extractFromAssets(context: Context, destination: File): Boolean {
            return try {
                context.assets.open(JNI_BINARY_NAME).use { input ->
                    FileOutputStream(destination).use { output ->
                        input.copyTo(output)
                    }
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        /**
         * Parse a UCI `info` line belonging to `multipv 1` and extract depth + cp/mate score.
         */
        fun parseInfoLine(line: String): ParsedInfo? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("info ")) {
                return null
            }
            val tokens = trimmed.split(Regex("\\s+"))
            if (tokens.size >= 2 && tokens[1] == "string") {
                return null
            }

            val multiPvIdx = tokens.indexOf("multipv")
            if (multiPvIdx != -1) {
                val pvNum = tokens.getOrNull(multiPvIdx + 1)?.toIntOrNull() ?: return null
                if (pvNum != 1) {
                    return null
                }
            }

            val scoreIdx = tokens.indexOf("score")
            if (scoreIdx == -1 || scoreIdx + 2 >= tokens.size) {
                return null
            }

            val scoreKind = tokens[scoreIdx + 1]
            val scoreVal = tokens[scoreIdx + 2].toIntOrNull() ?: return null

            var evalCp: Int? = null
            var mateIn: Int? = null
            when (scoreKind) {
                "cp" -> evalCp = scoreVal
                "mate" -> mateIn = scoreVal
                else -> return null
            }

            val depthIdx = tokens.indexOf("depth")
            val depth = if (depthIdx != -1) tokens.getOrNull(depthIdx + 1)?.toIntOrNull() else null

            return ParsedInfo(depth = depth, evalCp = evalCp, mateIn = mateIn)
        }

        /**
         * Parse any UCI `info ... [multipv k] ... score (cp|mate) X ... pv <move1> [move2]` line.
         */
        fun parseMultiPvInfoLine(line: String): PvLine? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("info ")) {
                return null
            }
            val tokens = trimmed.split(Regex("\\s+"))
            if (tokens.size >= 2 && tokens[1] == "string") {
                return null
            }

            val multiPvIdx = tokens.indexOf("multipv")
            val pvNum = if (multiPvIdx != -1) {
                tokens.getOrNull(multiPvIdx + 1)?.toIntOrNull() ?: return null
            } else {
                1
            }
            if (pvNum < 1) {
                return null
            }

            val scoreIdx = tokens.indexOf("score")
            if (scoreIdx == -1 || scoreIdx + 2 >= tokens.size) {
                return null
            }
            val scoreKind = tokens[scoreIdx + 1]
            val scoreVal = tokens[scoreIdx + 2].toIntOrNull() ?: return null

            var evalCp: Int? = null
            var mateIn: Int? = null
            when (scoreKind) {
                "cp" -> evalCp = scoreVal
                "mate" -> mateIn = scoreVal
                else -> return null
            }

            val pvIdx = tokens.indexOf("pv")
            if (pvIdx == -1 || pvIdx + 1 >= tokens.size) {
                return null
            }
            val firstMove = tokens[pvIdx + 1]
            if (firstMove.length < 4 || firstMove == "(none)" || firstMove == "0000") {
                return null
            }
            val ponderMove = tokens.getOrNull(pvIdx + 2)?.takeIf {
                it.length >= 4 && it != "(none)" && it != "0000"
            }

            val depthIdx = tokens.indexOf("depth")
            val depth = if (depthIdx != -1) tokens.getOrNull(depthIdx + 1)?.toIntOrNull() ?: 0 else 0

            return PvLine(
                multipv = pvNum,
                move = firstMove,
                ponder = ponderMove,
                evalCp = evalCp,
                mateIn = mateIn,
                depth = depth
            )
        }

        /**
         * Parse a UCI `bestmove` line into `(bestMove, ponder)`.
         */
        fun parseBestMoveLine(line: String): Pair<String?, String?>? {
            val trimmed = line.trim()
            if (trimmed != "bestmove" && !trimmed.startsWith("bestmove ")) {
                return null
            }
            val tokens = trimmed.split(Regex("\\s+"))
            val rawBest = tokens.getOrNull(1)
            val bestMove = if (rawBest.isNullOrEmpty() || rawBest == "(none)" || rawBest == "0000") {
                null
            } else {
                rawBest
            }

            val ponderIdx = tokens.indexOf("ponder")
            val rawPonder = if (ponderIdx != -1) tokens.getOrNull(ponderIdx + 1) else null
            val ponder = if (rawPonder.isNullOrEmpty() || rawPonder == "(none)" || rawPonder == "0000") {
                null
            } else {
                rawPonder
            }

            return bestMove to ponder
        }
    }
}
