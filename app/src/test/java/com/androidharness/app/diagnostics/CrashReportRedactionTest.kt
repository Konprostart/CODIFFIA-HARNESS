package com.androidharness.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A stored crash report must never carry a live credential.
 *
 * The report includes a logcat tail, and a log line can hold a pasted key, a token printed by
 * a build script, or a password in a failed request. The fixtures are assembled from parts and
 * kept low-entropy on purpose: GitHub push protection scans test sources and refuses any
 * literal that looks like a live key. The vendor shapes are still exercised by the prefix.
 */
class CrashReportRedactionTest {

    private val filler = "Aa0".repeat(12)

    /** Each entry: what the log line looks like, and the value that must not survive. */
    private val cases = listOf(
        "I/Key: openai key sk-proj-$filler" to "sk-proj-$filler",
        "I/Anthropic: sk-ant-api03-$filler" to "sk-ant-api03-$filler",
        "I/Groq: gsk_$filler" to "gsk_$filler",
        "I/Gh: ghp_$filler" to "ghp_$filler",
        "I/Net: Authorization: Bearer $filler" to "Bearer $filler",
        "I/Env: password=hunter2$filler" to "hunter2$filler",
        "I/Aws: AWS_SECRET_ACCESS_KEY=$filler" to filler,
        "I/Config: GITHUB_TOKEN=$filler" to filler,
        "I/Tg: bot 1234567890:$filler" to "1234567890:$filler",
    )

    private val report = buildString {
        append("{\n")
        append("  \"REPORT_ID\": \"0f8a2d4e-1111-2222-3333-444455556666\",\n")
        append("  \"ANDROID_VERSION\": \"16\",\n")
        append("  \"PHONE_MODEL\": \"Pixel 8\",\n")
        append("  \"STACK_TRACE\": \"java.lang.IllegalStateException: boom\\n\\tat com.androidharness.app.MainActivity.onCreate(MainActivity.kt:42)\",\n")
        append("  \"LOGCAT\": \"")
        append(cases.joinToString("\\n") { it.first })
        append("\\nI/Retrofit: ---> GET https://api.example.com/v1/models\"\n")
        append("}")
    }

    @Test
    fun `every fake secret is gone from the stored report`() {
        val redacted = redactCrashReport(report)
        for ((line, secret) in cases) {
            assertFalse("leaked from: $line", redacted.contains(secret))
        }
    }

    @Test
    fun `the stored file is still a JSON document whose fields read as before`() {
        val redacted = redactCrashReport(report)
        // LOGCAT comes back with real line breaks; the trace stays on one line.
        assertTrue(jsonStringField(redacted, "LOGCAT").orEmpty().contains("https://api.example.com/v1/models"))
        assertTrue(jsonStringField(redacted, "STACK_TRACE").orEmpty().contains("MainActivity.kt:42"))
        assertEquals("Pixel 8", jsonStringField(redacted, "PHONE_MODEL"))
        assertTrue(redacted.contains("REPORT_ID"))
    }

    @Test
    fun `a report with no secrets is unchanged`() {
        val plain = "{\"LOGCAT\": \"I/Foo: nothing to hide here\", \"STACK_TRACE\": \"E: x\"}"
        assertEquals(plain, redactCrashReport(plain))
    }

    @Test
    fun `a password on the second log line is redacted too`() {
        // A logcat field is one JSON string full of newline escapes; a rule that works per
        // line only fires once those are real newlines again.
        val newline = "\n"
        val twoLines = "{\"LOGCAT\": \"I/AAA: ok" + newline + "I/BBB: password=hunter2" + filler + "\"}"
        val logcat = jsonStringField(redactCrashReport(twoLines), "LOGCAT").orEmpty()
        assertFalse(logcat.contains("hunter2$filler"))
        assertTrue(logcat.contains("I/AAA: ok"))
    }

    @Test
    fun `a private key block never reaches the file`() {
        val body = "MIIE" + filler
        // Assembled from parts: a literal PEM header in a test source trips secret scanners.
        val begin = "-----BEGIN " + "RSA " + "PRIVATE KEY-----"
        val end = "-----END " + "RSA " + "PRIVATE KEY-----"
        val pem = "$begin" + "\\n" + body + "\\n" + end
        val redacted = redactCrashReport("{\"LOGCAT\": \"$pem\"}")
        assertFalse(redacted.contains(body))
        assertTrue(redacted.contains("[redacted]"))
    }

    /** The value of one string field of a JSON document, with its escapes resolved. */
    private fun jsonStringField(json: String, field: String): String? {
        val key = "\"" + field + "\""
        val at = json.indexOf(key)
        if (at < 0) return null
        var i = json.indexOf('"', at + key.length)
        if (i < 0) return null
        i += 1
        val out = StringBuilder()
        while (i < json.length) {
            val c = json[i]
            if (c == '"') return out.toString()
            if (c == '\\' && i + 1 < json.length) {
                when (json[i + 1]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> out.append(json.substring(i + 2, i + 6).toInt(16).toChar())
                    else -> out.append(json[i + 1])
                }
                i += if (json[i + 1] == 'u') 6 else 2
            } else {
                out.append(c)
                i += 1
            }
        }
        return out.toString()
    }
}
