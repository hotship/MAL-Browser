package com.shixu.minibrowser

import com.google.common.net.InternetDomainName
import java.util.Locale

internal object SiteStorage {
    private val localHost = Regex("""[0-9a-f-]{36}(?:\.mal|-mal)\.invalid""")

    fun key(host: String): String {
        val normalized = host.lowercase(Locale.ROOT).trimEnd('.')
        if (localHost.matches(normalized)) return normalized.replace(".mal.invalid", "-mal.invalid")
        return runCatching {
            val domain = InternetDomainName.from(normalized)
            if (domain.isUnderPublicSuffix) domain.topPrivateDomain().toString() else normalized
        }.getOrDefault(normalized)
    }

    fun clearableSites(removed: Set<String>, retained: Set<String>): Set<String> =
        (removed - retained).filter { site ->
            site.isNotBlank() && site != "mal.invalid" &&
                !runCatching { InternetDomainName.from(site).isPublicSuffix }.getOrDefault(false)
        }.toSet()

    fun engineTargets(clearable: Set<String>, retained: Set<String>): Set<String> =
        if (clearable.any(localHost::matches) && retained.none(localHost::matches)) {
            clearable + "mal.invalid"
        } else {
            clearable
        }
}
