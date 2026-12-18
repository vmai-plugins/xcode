package digital.vmstudio.code.core.connectors.drive

enum class DriveCollection(val title: String) {
    FILES("My Drive"), RECENT("Recent"), STARRED("Starred"), SHEETS("Sheets"), DOCS("Docs");

    internal fun query(folder: String?, search: String): String {
        val clauses = mutableListOf("trashed = false")
        val term = search.trim()
        if (folder != null || this == FILES && term.isEmpty()) {
            clauses += "'${escapeValue(folder ?: "root")}' in parents"
        } else {
            when (this) {
                STARRED -> clauses += "starred = true"
                SHEETS -> clauses += "mimeType = 'application/vnd.google-apps.spreadsheet'"
                DOCS -> clauses += "mimeType = 'application/vnd.google-apps.document'"
                RECENT -> clauses += "mimeType != 'application/vnd.google-apps.folder'"
                FILES -> Unit
            }
        }
        if (term.isNotEmpty()) clauses += "name contains '${escapeValue(term)}'"
        return clauses.joinToString(" and ")
    }

    private fun escapeValue(text: String) = text.replace("\\", "\\\\").replace("'", "\\'")
}
