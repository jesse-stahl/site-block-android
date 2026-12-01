package today.siteblock.core.usage

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import today.siteblock.core.Domain
import today.siteblock.core.PackageId

/** One UTC hour of use: seconds per app (package name) and per website (bare host). Never URLs, titles or content. */
@Serializable
data class UsageBucket(
    val apps: Map<String, Int> = emptyMap(),
    val domains: Map<String, Int> = emptyMap(),
    /** Bumped on every change, so the uploader knows which hours changed since they were last sent. */
    val revision: Int = 0,
)

@Serializable
data class UsageLedger(
    val hours: Map<String, UsageBucket> = emptyMap(),
    /** Hour key → the revision last uploaded. */
    val uploadedRevision: Map<String, Int> = emptyMap(),
)

data class UsageUpload(val hour: String, val apps: Map<String, Int>, val domains: Map<String, Int>, val revision: Int)

/** UTC hour keys like "2026-12-01T13", the id of a devices/android/usage document. */
object HourKey {
    private val format: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH").withZone(ZoneOffset.UTC)

    fun of(wallMs: Long): String = format.format(Instant.ofEpochMilli(wallMs))
}

/**
 * Totals foreground time per hour. Only valid package names and normalized domains are ever stored, so nothing else
 * can be uploaded. Not thread-safe: the app uses it on the main thread.
 */
class UsageMeter(initial: UsageLedger = UsageLedger()) {
    var ledger: UsageLedger = initial
        private set

    /**
     * Adds [seconds] to [packageId] and, when a browser showed a site, to its host. The host (even a full address)
     * is reduced with Domain.normalize; anything that isn't a valid id or domain is dropped. True if anything counted.
     */
    fun record(packageId: String?, host: String?, seconds: Int, wallMs: Long): Boolean {
        if (seconds <= 0) return false
        val app = packageId?.takeIf { PackageId.normalize(it) == it && it !in IGNORED_APPS }
        val domain = host?.let { Domain.normalize(it) }
        if (app == null && domain == null) return false
        val key = HourKey.of(wallMs)
        val bucket = ledger.hours[key] ?: UsageBucket()
        val next = UsageBucket(
            apps = if (app == null) bucket.apps else bucket.apps + (app to minOf(MAX_SECONDS, (bucket.apps[app] ?: 0) + seconds)),
            domains = if (domain == null) bucket.domains else bucket.domains + (domain to minOf(MAX_SECONDS, (bucket.domains[domain] ?: 0) + seconds)),
            revision = bucket.revision + 1,
        )
        ledger = ledger.copy(hours = ledger.hours + (key to next))
        return true
    }

    /** Hours within the last week that changed since their last upload, oldest first, capped to the top entries. */
    fun pendingUploads(wallNow: Long): List<UsageUpload> {
        val cutoff = HourKey.of(wallNow - RETENTION_MS)
        return ledger.hours.keys.sorted().mapNotNull { key ->
            val bucket = ledger.hours[key] ?: return@mapNotNull null
            if (key < cutoff || bucket.revision <= (ledger.uploadedRevision[key] ?: 0)) null
            else UsageUpload(key, top(bucket.apps, MAX_APPS), top(bucket.domains, MAX_DOMAINS), bucket.revision)
        }
    }

    fun markUploaded(uploads: List<UsageUpload>) {
        if (uploads.isEmpty()) return
        val marks = ledger.uploadedRevision.toMutableMap()
        for (u in uploads) marks[u.hour] = maxOf(marks[u.hour] ?: 0, u.revision)
        ledger = ledger.copy(uploadedRevision = marks)
    }

    /** Forgets hours older than a week. True if anything was dropped. */
    fun prune(wallNow: Long): Boolean {
        val cutoff = HourKey.of(wallNow - RETENTION_MS)
        val hours = ledger.hours.filterKeys { it >= cutoff }
        if (hours.size == ledger.hours.size) return false
        ledger = UsageLedger(hours, ledger.uploadedRevision.filterKeys { it >= cutoff })
        return true
    }

    companion object {
        const val MAX_APPS = 100
        const val MAX_DOMAINS = 200
        const val MAX_SECONDS = 3600
        const val RETENTION_MS = 7 * 86_400_000L

        /** The notification shade and lock screen aren't app use. */
        val IGNORED_APPS: Set<String> = setOf("com.android.systemui")

        private val json = Json { ignoreUnknownKeys = true }

        fun encode(ledger: UsageLedger): String = json.encodeToString(UsageLedger.serializer(), ledger)

        /** Never throws: usage is best-effort, so unreadable text gives an empty ledger. */
        fun decode(text: String): UsageLedger = runCatching { json.decodeFromString(UsageLedger.serializer(), text) }.getOrDefault(UsageLedger())

        private fun top(totals: Map<String, Int>, n: Int): Map<String, Int> =
            totals.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(n).associate { it.key to it.value }
    }
}
