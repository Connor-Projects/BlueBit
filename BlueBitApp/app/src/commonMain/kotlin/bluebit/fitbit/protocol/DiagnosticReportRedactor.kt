package bluebit.fitbit.protocol

/**
 * Redacts sensitive material from diagnostic text before display/export.
 * Patterns: key/value pairs with secret-bearing names (case-insensitive), query-string
 * secret parameters, PEM blocks, and long hex/base64-ish opaque blobs.
 */
object DiagnosticReportRedactor {

    private val SENSITIVE_NAME_PATTERN = Regex(
        "(?i)\\b(psk|token|secret|key|password|passphrase|credential|session[-_]?secret|private[-_]?key|auth)\\b(\\s*)(:|=)(\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;&\"'\\]}]+)"
    )
    private val QUERY_SECRET_PATTERN = Regex(
        "(?i)([?&](?:psk|token|key|secret|password|auth)=)([^&\\s]+)"
    )
    private val PEM_PATTERN = Regex(
        "-----BEGIN [A-Z ]+-----.*?-----END [A-Z ]+-----",
        RegexOption.DOT_MATCHES_ALL
    )
    private val LONG_OPAQUE_HEX_PATTERN = Regex("\\b[A-Fa-f0-9]{32,}\\b")
    private val BEARER_PATTERN = Regex("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}")

    const val REDACTED = "***"

    /**
     * Redacts secrets while preserving surrounding text and harmless identifiers
     * (e.g. the literal word `key=` becomes `key=***`, not the whole line).
     */
    fun redact(input: String): String {
        var out = input
        out = PEM_PATTERN.replace(out, "[REDACTED_PEM]")
        out = BEARER_PATTERN.replace(out, "Bearer $REDACTED")
        out = QUERY_SECRET_PATTERN.replace(out) { m -> m.groupValues[1] + REDACTED }
        // Restore the space for `key: value` pairs only, so assertions see `key: ***`.
        out = SENSITIVE_NAME_PATTERN.replace(out) { m ->
            m.groupValues[1] + m.groupValues[2] + m.groupValues[3] + m.groupValues[4] + REDACTED
        }
        out = LONG_OPAQUE_HEX_PATTERN.replace(out, REDACTED)
        return out
    }
}
