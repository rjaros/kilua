/*
 * Copyright (c) 2024 Robert Jaros
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package dev.kilua.ssr

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import net.jodah.expiringmap.ExpirationPolicy
import net.jodah.expiringmap.ExpiringMap
import org.primefaces.extensions.optimizerplugin.optimizer.CssCompressor
import org.redundent.kotlin.xml.PrintOptions
import org.redundent.kotlin.xml.xml
import org.slf4j.LoggerFactory
import java.io.StringWriter
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.reader

public const val DEFAULT_SSR_CACHE_TIME: Int = 10

internal class SsrException : Exception("SSR Exception")

/**
 * Server-Side Rendering engine for Kilua.
 *
 * @param nodeExecutable a path to the Node.js executable. If not provided, the default `node` command will be used.
 * @param port a port for the SSR service. If not provided, the default port `7788` will be used.
 * @param externalSsrService an external SSR service URL. If provided, the local SSR service will not be started.
 * @param rpcUrlPrefix a prefix for the Kilua RPC fullstack services.
 * @param rootId an ID of the root element in the HTML template.
 * @param contextPath a context path for the application.
 * @param cacheTime a default time to cache SSR content in minutes (default is 10).
 */
public class SsrEngine(
    nodeExecutable: String? = null,
    port: Int? = null,
    externalSsrService: String? = null,
    rpcUrlPrefix: String? = null,
    rootId: String? = null,
    contextPath: String? = null,
    private val cacheTime: Int = DEFAULT_SSR_CACHE_TIME
) {

    private val logger = LoggerFactory.getLogger(SsrEngine::class.java)

    private val json = Json { ignoreUnknownKeys = true }

    private var isSSR: Boolean = true
    private var workingDir: Path? = null
    private var nodeJsProcess: Process? = null
    private var isShuttingDown: Boolean = false
    private val lockingFlow = MutableStateFlow(false)

    private val ssrService: String = externalSsrService ?: "http://localhost:${port ?: 7788}"
    private val root: String = rootId ?: "root"

    private val httpClient = HttpClient(CIO)

    private var cssContent: String? = null
    private var cssProcessed: Boolean = false
    private var sitemapContent: String? = null
    private var indexTemplate: String = ""

    private val cssAssetsNames = setOf(
        "zzz-kilua-assets/k-style.css",
        "zzz-kilua-assets/k-animation.css",
        "zzz-kilua-assets/k-bootstrap.css",
        "zzz-kilua-assets/k-jetpack.css",
        "zzz-kilua-assets/k-splitjs.css",
        "zzz-kilua-assets/k-tabulator.css",
        "zzz-kilua-assets/k-tempus-dominus.css",
        "zzz-kilua-assets/k-toastify.css",
        "zzz-kilua-assets/k-tom-select.css",
        "zzz-kilua-assets/k-trix.css",
        "leaflet/dist/leaflet.css",
        "toastify-js/src/toastify.css",
        "trix/dist/trix.css"
    )

    private val cache: MutableMap<CacheKey, String> = ExpiringMap.builder()
        .expiration(cacheTime.toLong(), TimeUnit.MINUTES)
        .expirationPolicy(ExpirationPolicy.CREATED)
        .build()

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            close()
        })
        if (externalSsrService == null) {
            try {
                val ssrZip = this.javaClass.getResourceAsStream("/ssr.zip")
                if (ssrZip != null) {
                    workingDir = createTempDirectory("ssr")
                    FileUtils.unzip(ssrZip, workingDir!!.toFile())
                    indexTemplate = workingDir!!.resolve("index.html").readText()
                    val processBuilderParams = mutableListOf(nodeExecutable ?: "node", "main.bundle.js")
                    if (port != null) processBuilderParams.addAll(listOf("--port", port.toString()))
                    if (rpcUrlPrefix != null) processBuilderParams.addAll(listOf("--rpc-url-prefix", rpcUrlPrefix))
                    if (contextPath != null) processBuilderParams.addAll(listOf("--context-path", contextPath))
                    thread {
                        while (!isShuttingDown) {
                            val processBuilder = ProcessBuilder(*processBuilderParams.toTypedArray())
                            processBuilder.redirectErrorStream(true)
                            processBuilder.redirectOutput(ProcessBuilder.Redirect.INHERIT)
                            processBuilder.directory(workingDir!!.toFile())
                            logger.info("Node.js SSR process is starting")
                            nodeJsProcess = processBuilder.start()
                            Thread.sleep(1000)
                            lockingFlow.value = true
                            nodeJsProcess!!.waitFor()
                            lockingFlow.value = false
                            nodeJsProcess = null
                            Thread.sleep(1000)
                        }
                    }
                } else {
                    logger.warn("No SSR resources. Disabling SSR.")
                    isSSR = false
                }
            } catch (e: Exception) {
                logger.error("Failed to initialize SSR engine. Disabling SSR.", e)
                // Free resources if any were allocated before the exception
                close()
                isSSR = false
            }
        } else {
            lockingFlow.value = true
        }
    }

    /**
     * Get CSS stylesheet content for SSR.
     */
    public suspend fun getCssContent(): String {
        if (!isSSR) throw IllegalStateException("SSR is not enabled.")
        return cssContent ?: run {
            if (!lockingFlow.value) lockingFlow.first { it }
            val response = httpClient.post(ssrService)
            cssContent = if (response.status == HttpStatusCode.OK) {
                val textResponse = response.bodyAsText()
                if (textResponse.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        textResponse.split("\n").joinToString("\n") {
                            if (cssAssetsNames.contains(it) || it.startsWith("css/") || it.startsWith("modules/css/")) {
                                val cssCompressor = CssCompressor(workingDir!!.resolve(it).reader())
                                val writer = StringWriter()
                                cssCompressor.compress(writer, -1)
                                writer.toString()
                            } else workingDir!!.resolve(it).readText()
                        }
                    }
                } else {
                    ""
                }
            } else {
                throw Exception("Connection to the SSR service failed with status ${response.status}")
            }
            cssContent!!
        }
    }

    /**
     * Get root content for SSR.
     */
    public suspend fun getRootContent(uri: String, locale: String? = null): String {
        return getDataFromSsrService(HttpMethod.Get, uri, locale)
    }

    /**
     * Get metadata for SSR.
     */
    public suspend fun getMetadata(uri: String, locale: String? = null): Meta? {
        val metaJson = getDataFromSsrService(HttpMethod.Put, uri, locale)
        return if (metaJson.isEmpty()) {
            null
        } else {
            json.decodeFromString(metaJson)
        }
    }

    /**
     * Get CSS stylesheet content for SSR.
     */
    public suspend fun getSitemapContent(baseUrl: String): String {
        if (!isSSR) throw IllegalStateException("SSR is not enabled.")
        return sitemapContent ?: run {
            if (!lockingFlow.value) lockingFlow.first { it }
            val response = httpClient.patch(ssrService)
            sitemapContent = if (response.status == HttpStatusCode.OK) {
                val sitemapList = json.decodeFromString<List<Sitemap>>(response.bodyAsText())
                val sitemap = xml("urlset") {
                    xmlns = "http://www.sitemaps.org/schemas/sitemap/0.9"
                    sitemapList.forEach {
                        "url" {
                            "loc" {
                                -"$baseUrl${it.loc}"
                            }
                            it.lastmod?.let {
                                "lastmod" {
                                    -it
                                }
                            }
                            it.changefreq?.let {
                                "changefreq" {
                                    -it.lowercase()
                                }
                            }
                            it.priority?.let {
                                "priority" {
                                    -it.toString()
                                }
                            }
                        }
                    }
                }
                sitemap.toString(PrintOptions(singleLineTextElements = true))
            } else {
                throw Exception("Connection to the SSR service failed with status ${response.status}")
            }
            sitemapContent!!
        }
    }

    /**
     * Get client side content for SSR.
     */
    private suspend fun getDataFromSsrService(httpMethod: HttpMethod, uri: String, locale: String? = null): String {
        if (!isSSR) throw IllegalStateException("SSR is not enabled.")
        if (uri.count { it == '?' } > 1) {
            throw Exception("Invalid URI: $uri")
        }
        if (!lockingFlow.value) lockingFlow.first { it }
        val response = httpClient.request("$ssrService$uri") {
            method = httpMethod
            if (locale != null) {
                header("x-kilua-locale", locale)
            }
        }
        return if (response.status == HttpStatusCode.OK) {
            response.bodyAsText()
        } else if (response.status == HttpStatusCode.PreconditionFailed) {
            throw SsrException()
        } else {
            throw Exception("Connection to the SSR service failed with status ${response.status}")
        }
    }

    /**
     * Initialize global CSS stylesheet for SSR.
     */
    private suspend fun processCss() {
        if (!cssProcessed) {
            val cssTemplate = getCssContent()
            if (cssTemplate.isNotEmpty()) {
                indexTemplate = indexTemplate.replace("</head>", "<style>\n$cssTemplate\n</style>\n</head>")
            }
            cssProcessed = true
        }
    }

    /**
     * Get SSR content for the given URI and locale.
     */
    public suspend fun getSsrContent(uri: String, locale: String? = null): String {
        return try {
            processCss()
            if (cacheTime <= 0) {
                getInternalSsrContent(uri, locale)
            } else {
                cache.getOrPut(CacheKey(uri, locale)) {
                    getInternalSsrContent(uri, locale)
                }
            }
        } catch (_: SsrException) {
            indexTemplate
        } catch (e: Exception) {
            logger.error("Connection to the SSR service failed", e)
            restartSsrProcess()
            indexTemplate
        }
    }

    private suspend fun getInternalSsrContent(uri: String, locale: String?): String {
        val content = getRootContent(uri, locale)
        val meta = getMetadata(uri, locale)?.toHtml() ?: ""
        return indexTemplate
            .replace("<head>\n", "<head>\n$meta")
            .replace("<div id=\"$root\"></div>", "<div id=\"$root\">$content</div>")
    }

    /**
     * Restart the SSR Node.js process.
     */
    public suspend fun restartSsrProcess() {
        if (isSSR) {
            if (!lockingFlow.value) lockingFlow.first { it }
            try {
                httpClient.delete(ssrService)
            } catch (e: Exception) {
                if (e is CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                // ignore exceptions
            }
        }
    }

    /**
     * Close the SSR engine and stop the Node.js process.
     */
    public fun close() {
        if (isSSR) {
            logger.info("Shutting down SSR engine ...")
            isShuttingDown = true
            logger.info("Stopping Node.js SSR process ...")
            nodeJsProcess?.destroy()
            Thread.sleep(1000)
            logger.info("Deleting temporary SSR working directory ...")
            @OptIn(ExperimentalPathApi::class)
            workingDir?.deleteRecursively()
            logger.info("Shutdown complete")
        }
    }
}
