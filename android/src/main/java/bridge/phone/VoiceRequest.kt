package bridge.phone

// Lives only for this activity instance. Never resume stale speech after process recreation.
class VoiceRequest {
    private var started: Long? = null
    fun begin(now: Long): Boolean {
        if (started != null) return false
        started = now
        return true
    }
    fun complete(ok: Boolean, candidates: List<String>?, now: Long): String? {
        val start = started ?: return null
        started = null
        if (!ok || now - start !in 0L..60000L) return null
        return candidates?.firstOrNull()?.trim()?.takeIf { it.length in 1..320 && it.none(Char::isISOControl) }
    }
}
