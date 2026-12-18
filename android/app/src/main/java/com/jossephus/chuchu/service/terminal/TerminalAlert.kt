package com.jossephus.chuchu.service.terminal

/** Something the remote program did to get the user's attention. */
sealed interface TerminalAlert {
    /** BEL. Several bells in one frame arrive as one. */
    data object Bell : TerminalAlert

    /** OSC 9 (body only) or OSC 777;notify (title and body). */
    data class Notification(val title: String?, val body: String?) : TerminalAlert

    companion object {
        private const val FIELD_SEPARATOR = '\u001f'
        private const val RECORD_SEPARATOR = '\u001e'

        /** Reads the native queue: records of `title US body RS`. */
        fun parseNotifications(bytes: ByteArray): List<Notification> =
            bytes.toString(Charsets.UTF_8)
                .split(RECORD_SEPARATOR)
                .mapNotNull { record ->
                    if (record.isEmpty()) return@mapNotNull null
                    val title = record.substringBefore(FIELD_SEPARATOR).trim().ifEmpty { null }
                    val body =
                        record.substringAfter(FIELD_SEPARATOR, missingDelimiterValue = "").trim().ifEmpty { null }
                    if (title == null && body == null) null else Notification(title, body)
                }
    }
}
