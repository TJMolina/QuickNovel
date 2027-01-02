package com.lagradost.quicknovel.util

import android.content.Context
import android.os.Environment
import android.util.Log
import com.lagradost.quicknovel.MainAPI
import com.lagradost.quicknovel.SearchResponse
import com.lagradost.quicknovel.LoadResponse
import com.lagradost.quicknovel.StreamResponse
import com.lagradost.quicknovel.EpubResponse
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

object ProviderTester {
    private const val TAG = "ProviderTester"

    data class ErrorItem(
        val type: ErrorType,
        val message: String
    )

    enum class ErrorType {
        IMPERDONABLE,
        PERDONABLE
    }

    data class MethodTestResult(
        val errors: MutableList<ErrorItem> = mutableListOf()
    ) {
        fun addError(type: ErrorType, msg: String) {
            errors.add(ErrorItem(type, msg))
        }
    }

    data class TestedNovel(
        val name: String,
        val url: String,
        val chaptersCount: Int,
        val status: String?,
        val author: String?,
        val hasSynopsis: Boolean,
        val reviewsCount: Int,
        val hasReviewsSupport: Boolean
    )

    data class TestedHtml(
        val chapterName: String,
        val url: String,
        val htmlLength: Int
    )

    data class ProviderTestResult(
        val apiName: String,
        val mainUrl: String,
        val lang: String,
        val usesCloudflare: Boolean,
        var loadMainPageCount: Int = 0,
        var searchCount: Int = 0,
        val loadMainPageResult: MethodTestResult = MethodTestResult(),
        val searchResult: MethodTestResult = MethodTestResult(),
        val loadResult: MethodTestResult = MethodTestResult(),
        val loadHtmlResult: MethodTestResult = MethodTestResult(),
        val testedNovels: MutableList<TestedNovel> = mutableListOf(),
        val testedHtmls: MutableList<TestedHtml> = mutableListOf(),
        var success: Boolean = true
    ) {
        fun addError(method: String, type: ErrorType, msg: String) {
            val prefix = if (type == ErrorType.IMPERDONABLE) "❌ [IMPERDONABLE]" else "⚠️ [PERDONABLE]"
            println("[ProviderTester] [$apiName] $prefix [$method] $msg")
            
            when (method) {
                "loadMainPage" -> loadMainPageResult.addError(type, msg)
                "search" -> searchResult.addError(type, msg)
                "load" -> loadResult.addError(type, msg)
                "loadHtml" -> loadHtmlResult.addError(type, msg)
            }

            if (type == ErrorType.IMPERDONABLE) {
                success = false
            }
        }
    }

    suspend fun runAllTests(context: Context): List<ProviderTestResult> = withContext(Dispatchers.IO) {
        // Sort providers: non-Cloudflare first, Cloudflare last
        val apis = Apis.apis.sortedBy { it.usesCloudFlareKiller }
        println("\n========================================")
        println(" INICIANDO TEST SUITE DE PROVEEDORES")
        println(" Total de proveedores: ${apis.size}")
        println(" Orden: Sin Cloudflare primero, Con Cloudflare al final")
        println(" Concurrencia máxima: 5 proveedores simultáneos (Semaphore)")
        println(" Sin Timeouts (espera indefinida)")
        println("========================================\n")
        
        val semaphore = Semaphore(5)
        val results = Collections.synchronizedList(mutableListOf<ProviderTestResult>())

        val jobs = apis.map { api ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    println("[ProviderTester] 🚀 Iniciando proveedor: ${api.name} (Cloudflare=${api.usesCloudFlareKiller})")
                    val result = testProvider(api)
                    results.add(result)
                    generateReports(listOf(result))
                    result
                }
            }
        }
        jobs.awaitAll()

        println("\n========================================")
        println(" TODAS LAS PRUEBAS DE PROVEEDORES FINALIZADAS")
        println("========================================\n")

        return@withContext results
    }

    suspend fun runTestForProvider(apiName: String): ProviderTestResult? = withContext(Dispatchers.IO) {
        val api = Apis.getApiFromNameNull(apiName) ?: run {
            println("[ProviderTester] ❌ Proveedor '$apiName' no encontrado.")
            return@withContext null
        }
        println("[ProviderTester] Iniciando prueba individual para: $apiName")
        val result = testProvider(api)
        generateReports(listOf(result))
        return@withContext result
    }

    private suspend fun testProvider(api: MainAPI): ProviderTestResult {
        println("[ProviderTester] 🔄 [${api.name}] Iniciando pruebas (URL: ${api.mainUrl}, Lang: ${api.lang}, Cloudflare=${api.usesCloudFlareKiller})...")
        val result = ProviderTestResult(
            apiName = api.name,
            mainUrl = api.mainUrl,
            lang = api.lang,
            usesCloudflare = api.usesCloudFlareKiller
        )
        var mainPageNovels = listOf<SearchResponse>()

        // 1. Test loadMainPage
        try {
            if (api.hasMainPage) {
                println("[ProviderTester] [${api.name}] Probando loadMainPage()...")
                val mainPageRes = runCatching {
                    api.loadMainPage(
                        1,
                        api.mainCategories.firstOrNull()?.second,
                        api.orderBys.firstOrNull()?.second,
                        api.tags.firstOrNull()?.second
                    )
                }.getOrNull()

                if (mainPageRes == null || mainPageRes.list.isEmpty()) {
                    result.loadMainPageCount = 0
                    result.addError("loadMainPage", ErrorType.IMPERDONABLE, "No hay novelas en loadMainPage (lista vacía o nula)")
                } else {
                    result.loadMainPageCount = mainPageRes.list.size
                    println("[ProviderTester] [${api.name}] loadMainPage() retornó ${mainPageRes.list.size} novelas.")
                    if (mainPageRes.list.size < 2) {
                        result.addError("loadMainPage", ErrorType.IMPERDONABLE, "Hay menos de 2 novelas en loadMainPage (${mainPageRes.list.size})")
                    }
                    val topNovels = mainPageRes.list.take(2)
                    for ((index, novel) in topNovels.withIndex()) {
                        if (novel.name.isBlank()) {
                            result.addError("loadMainPage", ErrorType.IMPERDONABLE, "Novela #$index no tiene título")
                        }
                        if (novel.posterUrl.isNullOrBlank()) {
                            result.addError("loadMainPage", ErrorType.PERDONABLE, "Novela '${novel.name}' (${novel.url}) no tiene portada (posterUrl)")
                        }
                    }
                    mainPageNovels = topNovels
                }
            } else {
                println("[ProviderTester] [${api.name}] loadMainPage no soportado (hasMainPage = false)")
                result.addError("loadMainPage", ErrorType.PERDONABLE, "El proveedor no tiene habilitado loadMainPage (hasMainPage = false)")
            }
        } catch (t: Throwable) {
            result.addError("loadMainPage", ErrorType.IMPERDONABLE, "Excepción al ejecutar loadMainPage: ${t.localizedMessage ?: t.javaClass.simpleName}")
        }

        val searchResultsCollected = mutableListOf<SearchResponse>()

        // 2. Test search
        if (mainPageNovels.isEmpty()) {
            println("[ProviderTester] [${api.name}] loadMainPage está vacío o no disponible. Probando search con 'hell'...")
            try {
                val hellSearchRes = runCatching { api.search("hell") }.getOrNull()
                if (hellSearchRes.isNullOrEmpty()) {
                    result.searchCount = 0
                    result.addError("search", ErrorType.IMPERDONABLE, "Búsqueda con palabra 'hell' (por mainPage vacío) no arrojó resultados")
                } else {
                    result.searchCount = hellSearchRes.size
                    println("[ProviderTester] [${api.name}] search('hell') retornó ${hellSearchRes.size} resultados.")
                    for ((index, item) in hellSearchRes.withIndex()) {
                        if (item.name.isBlank()) {
                            result.addError("search", ErrorType.IMPERDONABLE, "Resultado de búsqueda #$index para 'hell' no tiene título")
                        }
                        if (item.posterUrl.isNullOrBlank()) {
                            result.addError("search", ErrorType.PERDONABLE, "Resultado '${item.name}' para 'hell' no tiene portada")
                        }
                    }
                    searchResultsCollected.addAll(hellSearchRes)
                }
            } catch (t: Throwable) {
                result.addError("search", ErrorType.IMPERDONABLE, "Excepción al buscar 'hell': ${t.localizedMessage ?: t.javaClass.simpleName}")
            }
        } else {
            println("[ProviderTester] [${api.name}] Probando search() con los títulos de las primeras ${mainPageNovels.size} novelas...")
            for (novel in mainPageNovels) {
                val query = novel.name.split(" ").filter { it.isNotBlank() }.take(3).joinToString(" ")
                if (query.isBlank()) continue
                try {
                    val searchRes = runCatching { api.search(query) }.getOrNull()
                    if (searchRes.isNullOrEmpty()) {
                        result.addError("search", ErrorType.IMPERDONABLE, "Búsqueda '$query' (basada en loadMainPage) no arrojó resultados")
                    } else {
                        println("[ProviderTester] [${api.name}] search('$query') retornó ${searchRes.size} resultados.")
                        for ((index, item) in searchRes.withIndex()) {
                            if (item.name.isBlank()) {
                                result.addError("search", ErrorType.IMPERDONABLE, "Resultado de búsqueda #$index para '$query' no tiene título")
                            }
                            if (item.posterUrl.isNullOrBlank()) {
                                result.addError("search", ErrorType.PERDONABLE, "Resultado '${item.name}' para '$query' no tiene portada")
                            }
                        }
                        searchResultsCollected.addAll(searchRes)
                    }
                } catch (t: Throwable) {
                    result.addError("search", ErrorType.IMPERDONABLE, "Excepción al buscar '$query': ${t.localizedMessage ?: t.javaClass.simpleName}")
                }
            }
            result.searchCount = searchResultsCollected.size
        }

        val novelsForLoading = mainPageNovels.ifEmpty { searchResultsCollected }

        // 3. Test load (novel details) & reviews SEQUENTIALLY
        val testNovels = novelsForLoading.distinctBy { it.url }.take(2)
        println("[ProviderTester] [${api.name}] Probando load() secuencialmente para ${testNovels.size} novelas...")
        val loadedResponses = mutableListOf<LoadResponse>()
        if (testNovels.isEmpty()) {
            result.addError("load", ErrorType.IMPERDONABLE, "No hay URLs de novelas disponibles para probar el método load()")
        } else {
            for (novel in testNovels) {
                try {
                    println("[ProviderTester] [${api.name}]   -> Llamando load(${novel.url}) [${novel.name}]")
                    val loadRes = api.load(novel.url)
                    if (loadRes == null) {
                        result.addError("load", ErrorType.IMPERDONABLE, "load() retornó null para '${novel.name}' (${novel.url})")
                    } else {
                        println("[ProviderTester] [${api.name}]   <- load() exitoso para '${loadRes.name}'")
                        
                        val chaptersCount = when (loadRes) {
                            is StreamResponse -> loadRes.data.size
                            is EpubResponse -> loadRes.downloadLinks.size + loadRes.downloadExtractLinks.size
                            else -> 0
                        }

                        val hasSynopsis = !loadRes.synopsis.isNullOrBlank()
                        val statusStr = loadRes.status?.toString() ?: "Desconocido"

                        // Test reviews if supported
                        var reviewsCount = 0
                        if (api.hasReviews) {
                            val reviews = runCatching { api.loadReviews(novel.url, 1, loadRes.reviewData) }.getOrNull() ?: emptyList()
                            reviewsCount = reviews.size
                            println("[ProviderTester] [${api.name}] loadReviews() para '${loadRes.name}' retornó $reviewsCount reseñas.")
                            if (reviews.isEmpty()) {
                                result.addError("load", ErrorType.PERDONABLE, "El proveedor soporta reseñas (hasReviews=true) pero loadReviews retornó lista vacía para '${loadRes.name}' (${novel.url})")
                            }
                        }

                        result.testedNovels.add(
                            TestedNovel(
                                name = loadRes.name,
                                url = novel.url,
                                chaptersCount = chaptersCount,
                                status = statusStr,
                                author = loadRes.author,
                                hasSynopsis = hasSynopsis,
                                reviewsCount = reviewsCount,
                                hasReviewsSupport = api.hasReviews
                            )
                        )

                        if (loadRes.name.isBlank()) {
                            result.addError("load", ErrorType.IMPERDONABLE, "Novela cargada '${novel.url}' no tiene título")
                        }
                        if (loadRes.synopsis.isNullOrBlank()) {
                            result.addError("load", ErrorType.PERDONABLE, "Novela '${loadRes.name}' no tiene sinopsis")
                        }
                        if (loadRes.author.isNullOrBlank()) {
                            result.addError("load", ErrorType.PERDONABLE, "Novela '${loadRes.name}' no tiene autor")
                        }
                        if (loadRes.status == null) {
                            result.addError("load", ErrorType.PERDONABLE, "Novela '${loadRes.name}' no tiene estado (status)")
                        }
                        if (loadRes.posterUrl.isNullOrBlank()) {
                            result.addError("load", ErrorType.PERDONABLE, "Novela '${loadRes.name}' no tiene portada en load()")
                        }

                        println("[ProviderTester] [${api.name}]      Capítulos detectados: $chaptersCount")
                        if (chaptersCount < 1) {
                            result.addError("load", ErrorType.IMPERDONABLE, "Novela '${loadRes.name}' no tiene capítulos o enlaces de descarga (0 capítulos/enlaces)")
                        }

                        loadedResponses.add(loadRes)
                    }
                } catch (t: Throwable) {
                    result.addError("load", ErrorType.IMPERDONABLE, "Excepción al cargar '${novel.url}': ${t.localizedMessage ?: t.javaClass.simpleName}")
                }
            }

            // 4. Test loadHtml SEQUENTIALLY
            for (loadRes in loadedResponses) {
                val chaptersToTest = when (loadRes) {
                    is StreamResponse -> loadRes.data.take(2)
                    else -> emptyList()
                }

                if (chaptersToTest.isEmpty() && loadRes is StreamResponse) {
                    result.addError("loadHtml", ErrorType.IMPERDONABLE, "No hay capítulos disponibles para probar loadHtml en '${loadRes.name}'")
                } else {
                    println("[ProviderTester] [${api.name}] Probando loadHtml() secuencialmente para ${chaptersToTest.size} capítulos de '${loadRes.name}'...")
                    for (chapter in chaptersToTest) {
                        try {
                            val html = api.loadHtml(chapter.url)
                            val htmlLen = html?.length ?: 0
                            println("[ProviderTester] [${api.name}]   -> loadHtml(${chapter.url}) [${chapter.name}] -> Longitud HTML: $htmlLen")
                            
                            result.testedHtmls.add(
                                TestedHtml(
                                    chapterName = chapter.name,
                                    url = chapter.url,
                                    htmlLength = htmlLen
                                )
                            )

                            if (html == null) {
                                result.addError("loadHtml", ErrorType.IMPERDONABLE, "loadHtml retornó null para el capítulo '${chapter.name}' (${chapter.url})")
                            } else if (html.isBlank()) {
                                result.addError("loadHtml", ErrorType.IMPERDONABLE, "loadHtml retornó texto vacío para el capítulo '${chapter.name}' (${chapter.url})")
                            }
                        } catch (t: Throwable) {
                            result.addError("loadHtml", ErrorType.IMPERDONABLE, "Excepción al cargar HTML del capítulo '${chapter.name}': ${t.localizedMessage ?: t.javaClass.simpleName}")
                        }
                    }
                }
            }
        }

        val imperdonablesCount = listOf(result.loadMainPageResult, result.searchResult, result.loadResult, result.loadHtmlResult).sumOf { it.errors.count { e -> e.type == ErrorType.IMPERDONABLE } }
        val perdonablesCount = listOf(result.loadMainPageResult, result.searchResult, result.loadResult, result.loadHtmlResult).sumOf { it.errors.count { e -> e.type == ErrorType.PERDONABLE } }
        println("[ProviderTester] 🏁 [${api.name}] Finalizado. Éxito=${result.success} | Errores Imperdonables=$imperdonablesCount | Errores Perdonables=$perdonablesCount")

        return result
    }

    private fun generateReports(results: List<ProviderTestResult>) {
        try {
            val reportsDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ProviderReports")
            if (!reportsDir.exists()) {
                reportsDir.mkdirs()
            }

            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
            val timestamp = dateFormat.format(Date())

            for (res in results) {
                val safeName = res.apiName.replace(Regex("[^A-Za-z0-9_-]"), "_")
                val statusStr = if (res.success) "Exito" else "Falla"
                val reportFile = File(reportsDir, "report_${res.lang}_${safeName}_${statusStr}.txt")

                val sb = StringBuilder()
                sb.append("========================================\n")
                sb.append(" REPORTE DE PRUEBAS DE PROVEEDOR\n")
                sb.append("========================================\n")
                // Orden requerido: estado general, proveedor, usa cloudflare, url, fecha de ejecucion
                sb.append("Estado general: ${if (res.success) "EXITOSO" else "FALLIDO"}\n")
                sb.append("Proveedor: ${res.apiName}\n")
                sb.append("Usa Cloudflare: ${if (res.usesCloudflare) "Sí" else "No"}\n")
                sb.append("URL: ${res.mainUrl}\n")
                sb.append("Fecha de ejecución: $timestamp\n")
                sb.append("----------------------------------------\n\n")

                // 1. LOAD MAIN PAGE
                sb.append("--- LOAD MAIN PAGE ---\n")
                sb.append("Novelas encontradas: ${res.loadMainPageCount}\n")
                appendErrorsList(sb, res.loadMainPageResult)
                sb.append("\n")

                // 2. SEARCH
                sb.append("--- SEARCH ---\n")
                sb.append("Novelas encontradas: ${res.searchCount}\n")
                appendErrorsList(sb, res.searchResult)
                sb.append("\n")
                
                // 3. LOAD
                sb.append("--- LOAD ---\n")
                if (res.testedNovels.isNotEmpty()) {
                    sb.append("Novelas probadas:\n")
                    for ((idx, nov) in res.testedNovels.withIndex()) {
                        sb.append("  ${idx + 1}.\n")
                        sb.append("    - Nombre: ${nov.name}\n")
                        sb.append("    - Url: ${nov.url}\n")
                        sb.append("    - Capitulos: ${nov.chaptersCount}\n")
                        sb.append("    - status: ${nov.status ?: "N/A"}\n")
                        sb.append("    - autor: ${nov.author ?: "N/A"}\n")
                        sb.append("    - sipnopsis: ${if (nov.hasSynopsis) "tiene" else "no tiene"}\n")
                        
                        val reviewsText = if (nov.hasReviewsSupport) {
                            if (nov.reviewsCount > 0) {
                                "tiene (${nov.reviewsCount} comentarios)"
                            } else {
                                "no tiene (0 comentarios. Puede ser un error.)"
                            }
                        } else {
                            "no soporta reviews"
                        }
                        sb.append("    - reviews: $reviewsText\n")
                    }
                    sb.append("\n")
                }
                appendErrorsList(sb, res.loadResult)
                sb.append("\n")

                // 4. LOAD HTML
                sb.append("--- LOAD HTML ---\n")
                if (res.testedHtmls.isNotEmpty()) {
                    sb.append("Capítulos probados:\n")
                    for ((idx, hInfo) in res.testedHtmls.withIndex()) {
                        sb.append("  ${idx + 1}.\n")
                        sb.append("    - Capítulo: ${hInfo.chapterName}\n")
                        sb.append("    - Longitud del HTML: ${hInfo.htmlLength} caracteres\n")
                    }
                    sb.append("\n")
                }
                appendErrorsList(sb, res.loadHtmlResult)
                sb.append("\n")

                sb.append("========================================\n")

                reportFile.writeText(sb.toString())
                println("[ProviderTester] 📁 Reporte para '${res.apiName}' guardado exitosamente en: ${reportFile.absolutePath}")
            }
            if (results.size > 1) {
                println("[ProviderTester] 📁 Todos los ${results.size} reportes .txt fueron guardados exitosamente en la carpeta Downloads: ${reportsDir.absolutePath}")
            }
        } catch (t: Throwable) {
            println("[ProviderTester] ❌ Error generando reportes: ${t.localizedMessage}")
            Log.e(TAG, "Error generating reports: ${t.localizedMessage}", t)
        }
    }

    private fun appendErrorsList(sb: StringBuilder, methodResult: MethodTestResult) {
        val imperdonables = methodResult.errors.filter { res -> res.type == ErrorType.IMPERDONABLE }
        val perdonables = methodResult.errors.filter { res -> res.type == ErrorType.PERDONABLE }

        if (imperdonables.isEmpty() && perdonables.isEmpty()) {
            sb.append("  - 0 errores encontrados\n")
            return
        }

        if (imperdonables.isNotEmpty()) {
            sb.append("Errores imperdonables (${imperdonables.size}):\n")
            for (err in imperdonables) {
                sb.append("  - ${err.message}\n")
            }
        }

        if (perdonables.isNotEmpty()) {
            sb.append("Errores perdonables (${perdonables.size}):\n")
            for (err in perdonables) {
                sb.append("  - ${err.message}\n")
            }
        }
    }
}
