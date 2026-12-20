package digital.vmstudio.code.core.ai.skills

import digital.vmstudio.code.core.common.error.VmError
import digital.vmstudio.code.core.common.result.VmResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Performs a live HTTP + DOM/Tag QA audit on a web URL:
 * - HTTP status, response time, redirect target
 * - SEO metadata (title, meta description, canonical, H1 count)
 * - Marketing/Tracking tags (GTM, GA4, Google Ads, Meta Pixel, LiteSpeed JS delay)
 * - Forms detection (Fluent Forms, CF7, WPForms, Elementor) & mixed content check
 */
@Singleton
class BrowserQaAuditor @Inject constructor() {

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun audit(rawUrl: String): VmResult<String> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim().let {
            if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it"
        }
        val started = System.currentTimeMillis()
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "X-Codes-QA-Auditor/1.0")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val elapsedMs = System.currentTimeMillis() - started
                val finalUrl = response.request.url.toString()
                val html = response.body?.string().orEmpty().take(350_000)

                val title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    .find(html)?.groupValues?.get(1)?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
                val metaDesc = Regex("<meta[^>]+name=[\"']description[\"'][^>]+content=[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.get(1)?.trim().orEmpty()
                val canonical = Regex("<link[^>]+rel=[\"']canonical[\"'][^>]+href=[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.get(1)?.trim().orEmpty()
                val h1Count = Regex("<h1\\b", RegexOption.IGNORE_CASE).findAll(html).count()

                val gtmIds = Regex("GTM-[A-Z0-9]+").findAll(html).map { it.value }.distinct().toList()
                val adsIds = Regex("AW-[0-9]{6,}").findAll(html).map { it.value }.distinct().toList()
                val ga4Ids = Regex("G-[A-Z0-9]{6,}").findAll(html).map { it.value }.distinct().toList()
                val googleTags = Regex("GT-[A-Z0-9]{6,}").findAll(html).map { it.value }.distinct().toList()
                val hasDataLayer = html.contains("dataLayer", ignoreCase = false)
                val hasGtag = html.contains("gtag(", ignoreCase = false)
                val hasGenerateLead = html.contains("generate_lead", ignoreCase = false)
                val liteSpeedDelayedTags = html.contains("type=\"litespeed/javascript\"", ignoreCase = true) &&
                    (gtmIds.isNotEmpty() || adsIds.isNotEmpty() || ga4Ids.isNotEmpty())

                val formSignals = buildList {
                    if (html.contains("fluentform", ignoreCase = true)) add("fluentform")
                    if (html.contains("wpcf7", ignoreCase = true)) add("contact-form-7")
                    if (html.contains("wpforms", ignoreCase = true)) add("wpforms")
                    if (html.contains("elementor-form", ignoreCase = true)) add("elementor-form")
                }
                val formTagCount = Regex("<form\\b", RegexOption.IGNORE_CASE).findAll(html).count()

                val mixedContentCount = if (finalUrl.startsWith("https://")) {
                    Regex("(?:src|href)=[\"']http://", RegexOption.IGNORE_CASE).findAll(html).count()
                } else {
                    0
                }

                val report = buildJsonObject {
                    put("url", url)
                    put("finalUrl", finalUrl)
                    put("httpStatus", response.code)
                    put("responseTimeMs", elapsedMs)
                    put("htmlBytes", html.length)
                    putJsonObject("seo") {
                        put("title", title)
                        put("metaDescriptionLength", metaDesc.length)
                        put("canonical", canonical)
                        put("h1Count", h1Count)
                    }
                    putJsonObject("tracking") {
                        putJsonArray("gtmIds") { gtmIds.forEach { add(it) } }
                        putJsonArray("googleAdsIds") { adsIds.forEach { add(it) } }
                        putJsonArray("ga4Ids") { ga4Ids.forEach { add(it) } }
                        putJsonArray("googleTagIds") { googleTags.forEach { add(it) } }
                        put("hasDataLayer", hasDataLayer)
                        put("hasGtag", hasGtag)
                        put("hasGenerateLeadEvent", hasGenerateLead)
                        put("liteSpeedDelayedScriptsDetected", liteSpeedDelayedTags)
                    }
                    putJsonObject("forms") {
                        put("formTagCount", formTagCount)
                        putJsonArray("detectedPlugins") { formSignals.forEach { add(it) } }
                    }
                    put("mixedContentAssetCount", mixedContentCount)
                }
                VmResult.Success(report.toString())
            }
        }.getOrElse { error ->
            VmResult.Failure(
                VmError.Network(
                    summary = "Browser QA audit failed for $url",
                    reason = error.message ?: error.javaClass.simpleName,
                ),
            )
        }
    }
}
