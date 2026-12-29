package app.pi.film.doc

/**
 * Process-wide lock that serialises every `film.html` read-modify-write cycle
 * (native Director Console edits, history restore, caption edits and bridge/agent ops).
 * Prevents a user drag from racing an agent `film apply` and clobbering its changes.
 */
object FilmFileLock {
    val lock: Any = Any()
}
