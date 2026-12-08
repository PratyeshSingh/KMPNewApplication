package com.carousell.testmyapplication.network.ktor.core.di

import com.carousell.testmyapplication.logger.logMessage
import com.carousell.testmyapplication.network.ktor.core.DefaultHeaderProvider
import com.carousell.testmyapplication.network.ktor.core.HeaderProvider
import com.carousell.testmyapplication.network.ktor.core.installRequestInterceptor
import com.carousell.testmyapplication.network.ktor.core.installResponseInterceptor
import com.carousell.testmyapplication.network.ktor.core.serialization.BooleanIntSerializer
import com.carousell.testmyapplication.network.ktor.core.serialization.InstantIso8601Serializer
import com.foundation.preferences.AppDataStore
import com.foundation.preferences.di.PreferencesModule
import dev.skymansandy.wiretap.domain.model.config.http.LogRetention
import dev.skymansandy.wiretap.plugin.http.WiretapKtorHttpPlugin
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.auth.providers.BearerTokens
import io.ktor.client.plugins.auth.providers.bearer
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodedPath
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import org.koin.core.annotation.ComponentScan
import org.koin.core.annotation.Module
import org.koin.core.annotation.Named
import org.koin.core.annotation.Single
import kotlin.time.Instant

// Guard to prevent concurrent multiple 401 token refresh API calls
private val tokenRefreshMutex = Mutex()
private const val REQ_TIMEOUT = 60000L

private fun createRefreshHttpClient(): HttpClient {
    return HttpClient {
        engine {
            followRedirects = true
        }
        install(ContentNegotiation) {
            json(
                Json {
                    ignoreUnknownKeys = true
                    coerceInputValues = true
                }
            )
        }
        install(HttpTimeout) {
            requestTimeoutMillis = REQ_TIMEOUT
            connectTimeoutMillis = REQ_TIMEOUT
            socketTimeoutMillis = REQ_TIMEOUT
        }
        install(Logging) {
            level = LogLevel.ALL
            logger = object : io.ktor.client.plugins.logging.Logger {
                override fun log(message: String) {
                    logMessage("[RefreshClient] $message")
                }
            }
        }
        defaultRequest {
            url("https://your-api-domain.com/")
            contentType(ContentType.Application.Json)
        }
    }
}

private fun createHttpClient(
    headerProvider: HeaderProvider,
    appDataStore: AppDataStore,
    refreshClient: HttpClient,
): HttpClient {
    val json =
        Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            serializersModule =
                SerializersModule {
                    // Register custom serializers here
                    contextual(Instant::class, InstantIso8601Serializer)
                    contextual(Boolean::class, BooleanIntSerializer)
                }
        }

    val mainClient = HttpClient {
        install(WiretapKtorHttpPlugin) {
            enabled = true // default
            shouldLog = { url, method -> true } // default: log everything
            logRetention = LogRetention.Days(7)
            maxContentLength = 100 * 1024 // truncate bodies > 100 KB
//            headerAction = { key ->
//                when {
//                    key.equals("Authorization", ignoreCase = true) -> HeaderAction.Mask()
//                    key.equals("Cookie", ignoreCase = true) -> HeaderAction.Skip
//                    else -> HeaderAction.Keep
//                }
//            }
        }
        installRequestInterceptor()
        installResponseInterceptor()

        // Apply dynamic headers from HeaderProvider (suspendable)
        install("HeaderProviderPlugin") {
            requestPipeline.intercept(HttpRequestPipeline.State) {
                headerProvider.getHeaders().forEach { (key, value) ->
                    context.header(key, value)
                }
                proceed()
            }
        }

        engine {
            followRedirects = true
        }

        // 1. CONTENT-TYPE OVERRIDE (Serves application/json anyway)
        install(ContentNegotiation) {
            // If API returns plain text but holds valid JSON, parse it as JSON
            json(json, contentType = ContentType.Any)
        }

        // 2. RETRY INTERCEPTOR (Ktor 3 structure)
        install(HttpRequestRetry) {
            maxRetries = 3
            retryOnServerErrors() // Automatically handles 5xx HTTP codes
            retryOnExceptionIf { _, cause ->
                // Recover on socket, network connection timeouts or drops
                cause is ConnectTimeoutException || cause is SocketTimeoutException
            }
            exponentialDelay(base = 2.0, maxDelayMs = 4000)
        }

        install(HttpTimeout) {
            requestTimeoutMillis = REQ_TIMEOUT
            socketTimeoutMillis = REQ_TIMEOUT
        }

        // 3. AUTHENTICATOR (401 Interceptor with lock protection)
        install(Auth) {
            bearer {
                loadTokens {
                    // Normally loaded from Multiplatform Settings / DataStore
                    val accessToken = appDataStore.getData(AppDataStore.ACCESS_TOKEN) ?: ""
                    val refreshToken = appDataStore.getData(AppDataStore.REFRESH_TOKEN)
                    if (accessToken.isNotEmpty()) {
                        BearerTokens(accessToken = accessToken, refreshToken = refreshToken)
                    } else {
                        null
                    }
                }

                refreshTokens {
                    tokenRefreshMutex.withLock {
                        // 1. Double-Check Lock: Avoid redundant refresh calls if another thread already refreshed
                        val currentSavedAccessToken = appDataStore.getData(AppDataStore.ACCESS_TOKEN)
                        val currentSavedRefreshToken = appDataStore.getData(AppDataStore.REFRESH_TOKEN)

                        val previousAccessToken = oldTokens?.accessToken
                        if (!currentSavedAccessToken.isNullOrEmpty() && currentSavedAccessToken != previousAccessToken) {
                            logMessage("Token already refreshed by a concurrent request. Reusing new tokens.")
                            return@withLock BearerTokens(
                                accessToken = currentSavedAccessToken,
                                refreshToken = currentSavedRefreshToken
                            )
                        }

                        logMessage("Authenticating token refresh process...")
                        try {
                            // Hit refresh endpoint
                            // NOTE: markAsRefreshTokenRequest() tells Ktor's Auth plugin NOT to intercept this request
                            val response = refreshClient.post("auth/refresh") {
                                setBody(RefreshTokenRequest(refreshToken = currentSavedRefreshToken))
                                markAsRefreshTokenRequest() // Prevents infinite 401 loops on refresh API
                            }

                            if (response.status.isSuccess()) {
                                val tokenResponse = response.body<RefreshTokenResponse>()
                                val newAccessToken = tokenResponse.accessToken
                                val newRefreshToken = tokenResponse.refreshToken ?: currentSavedRefreshToken

                                // Persist updated tokens
                                appDataStore.updateData(AppDataStore.ACCESS_TOKEN, newAccessToken)
                                if (newRefreshToken != null) {
                                    appDataStore.updateData(AppDataStore.REFRESH_TOKEN, newRefreshToken)
                                }

                                BearerTokens(
                                    accessToken = newAccessToken,
                                    refreshToken = newRefreshToken
                                )
                            } else {
                                logMessage("Auth token refresh failed with status: ${response.status}")
                                // Refresh token itself is expired/invalid -> Clear stored credentials to force re-login
                                appDataStore.updateData(AppDataStore.ACCESS_TOKEN, "")
                                appDataStore.updateData(AppDataStore.REFRESH_TOKEN, "")
                                null
                            }
                        } catch (e: Exception) {
                            logMessage("Critical auth token refresh failed: ${e.message}")
                            // Triggers application logout broadcast, resets storage here
                            null
                        }
                    }
                }

                // 4. PREVENTING AUTH HEADERS ON UNPROTECTED / PUBLIC ENDPOINTS
                sendWithoutRequest { request ->
                    val path = request.url.encodedPath
                    val host = request.url.host

                    // Exclude external CDNs, third-party domains, and public endpoints (e.g. login, register, refresh)
                    val isOurDomain = host.contains("your-api-domain.com")
                    val isPublicEndpoint = path.contains("/auth/login") ||
                            path.contains("/auth/register") ||
                            path.contains("/auth/refresh")

                    // Only send Authorization header proactively if targeting our domain AND it's a protected endpoint
                    isOurDomain && !isPublicEndpoint
                }
            }
        }

        // 5. DEVELOPMENT LOGGING (Helps diagnose network payloads)
        install(Logging) {
            level = LogLevel.ALL
            logger =
                object : io.ktor.client.plugins.logging.Logger {
                    override fun log(message: String) {
                        logMessage(message)
                    }
                }
        }
    }

    // Automatically close refreshClient when mainClient is closed (e.g., in unit/integration tests)
    mainClient.coroutineContext[Job]?.invokeOnCompletion {
        refreshClient.close()
    }

    return mainClient
}

@Serializable
data class RefreshTokenRequest(
    val refreshToken: String?
)

@Serializable
data class RefreshTokenResponse(
    val accessToken: String,
    val refreshToken: String? = null
)

@Module(includes = [PreferencesModule::class])
@ComponentScan("com.carousell.testmyapplication.network.ktor.core")
class NetworkModule {
    @Single
    fun headerProvider(appDataStore: AppDataStore): HeaderProvider = DefaultHeaderProvider(appDataStore)

    @Single
    @Named("RefreshClient")
    fun refreshHttpClient(): HttpClient = createRefreshHttpClient()

    @Single
    fun httpClient(
        headerProvider: HeaderProvider,
        appDataStore: AppDataStore,
        @Named("RefreshClient") refreshClient: HttpClient,
    ): HttpClient = createHttpClient(headerProvider, appDataStore, refreshClient)
}
