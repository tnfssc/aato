package page.sharath.aato.core

/**
 * Quote-aware parser for aato's in-process fast-path CLI chains (`phone`, `data`, `history`).
 *
 * Allows quoted currency (`"$50"`), semicolons, pipes, newlines, escapes (`\"`), and empty
 * quoted strings (`""`) to execute in-process without falling back to `/system/bin/sh` (where
 * `"$50"` would silently expand `$5` to empty and corrupt typed text).
 */
object ShellCommandParser {
    private val FAST_PATH_COMMANDS = setOf("phone", "data", "history")

    data class FastPathChain(
        val segments: List<String>,
        val tokens: List<List<String>>,
    )

    fun parseFastPathChain(cmd: String): FastPathChain? {
        val segments = splitLogicalAnd(cmd) ?: return null
        if (segments.isEmpty()) return null
        val parsed = ArrayList<List<String>>(segments.size)
        for (seg in segments) {
            val toks = tokenize(seg) ?: return null
            if (toks.isEmpty() || toks[0] !in FAST_PATH_COMMANDS) return null
            parsed.add(toks)
        }
        return FastPathChain(segments = segments, tokens = parsed)
    }

    /**
     * Splits [cmd] on unquoted `&&` while rejecting unquoted shell metacharacters
     * (`|`, `>`, `<`, `;`, `\n`, `` ` ``, single `&`, or unquoted `$`) and double-quoted
     * command substitutions (`$(` / unescaped `` ` ``).
     */
    fun splitLogicalAnd(cmd: String): List<String>? {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < cmd.length) {
            val ch = cmd[i]
            when (quote) {
                '\'' -> {
                    if (ch == '\'') quote = null
                    cur.append(ch)
                }
                '"' -> {
                    if (ch == '\\' && i + 1 < cmd.length) {
                        cur.append(ch).append(cmd[i + 1])
                        i += 2
                        continue
                    }
                    if (ch == '`') return null
                    if (ch == '$' && i + 1 < cmd.length && (cmd[i + 1] == '(' || cmd[i + 1] == '{')) {
                        return null
                    }
                    if (ch == '"') quote = null
                    cur.append(ch)
                }
                else -> {
                    when (ch) {
                        '\'', '"' -> {
                            quote = ch
                            cur.append(ch)
                        }
                        '\\' -> {
                            if (i + 1 >= cmd.length) return null
                            cur.append(ch).append(cmd[i + 1])
                            i += 2
                            continue
                        }
                        '|', '>', '<', ';', '\n', '\r', '`', '$' -> return null
                        '&' -> {
                            if (i + 1 < cmd.length && cmd[i + 1] == '&') {
                                val seg = cur.toString().trim()
                                if (seg.isEmpty()) return null
                                parts.add(seg)
                                cur.clear()
                                i += 2
                                continue
                            } else {
                                return null
                            }
                        }
                        else -> cur.append(ch)
                    }
                }
            }
            i++
        }
        if (quote != null) return null
        val tail = cur.toString().trim()
        if (tail.isEmpty()) return null
        parts.add(tail)
        return parts
    }

    /**
     * Tokenizes one fast-path command segment, preserving empty quoted strings (`""`, `''`),
     * POSIX concatenated quotes (`'it'\''s'`), and backslash escapes (`\"`, `\\`, `\ `).
     */
    fun tokenize(segment: String): List<String>? {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var hasToken = false
        var quote: Char? = null
        var i = 0
        while (i < segment.length) {
            val ch = segment[i]
            when (quote) {
                '\'' -> {
                    if (ch == '\'') {
                        quote = null
                    } else {
                        cur.append(ch)
                    }
                }
                '"' -> {
                    if (ch == '"') {
                        quote = null
                    } else if (ch == '\\' && i + 1 < segment.length) {
                        val next = segment[i + 1]
                        when (next) {
                            '"', '\\', '$', '`' -> {
                                cur.append(next)
                                i += 2
                                continue
                            }
                            else -> {
                                cur.append(ch).append(next)
                                i += 2
                                continue
                            }
                        }
                    } else {
                        cur.append(ch)
                    }
                }
                else -> {
                    when {
                        ch == '\'' || ch == '"' -> {
                            quote = ch
                            hasToken = true
                        }
                        ch == '\\' -> {
                            if (i + 1 >= segment.length) return null
                            cur.append(segment[i + 1])
                            hasToken = true
                            i += 2
                            continue
                        }
                        ch.isWhitespace() -> {
                            if (hasToken) {
                                out.add(cur.toString())
                                cur.clear()
                                hasToken = false
                            }
                        }
                        else -> {
                            cur.append(ch)
                            hasToken = true
                        }
                    }
                }
            }
            i++
        }
        if (quote != null) return null
        if (hasToken) out.add(cur.toString())
        return out
    }
}
