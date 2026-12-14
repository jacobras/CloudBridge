package nl.jacobras.cloudbridge.service.oauth

import de.jensklingenberg.ktorfit.Ktorfit
import de.jensklingenberg.ktorfit.ktorfit
import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import nl.jacobras.cloudbridge.CloudBridge.defaultHttpClient
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.CloudService
import nl.jacobras.cloudbridge.auth.ClientInfo
import nl.jacobras.cloudbridge.auth.CloudAccessToken
import nl.jacobras.cloudbridge.auth.TokenRefresher
import nl.jacobras.cloudbridge.auth.TokenResponse
import nl.jacobras.cloudbridge.ratelimit.RateLimiter
import nl.jacobras.cloudbridge.service.CallDispatcher
import nl.jacobras.cloudbridge.service.rateLimitBackoff
import nl.jacobras.cloudbridge.util.TokenScopedCache
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration

/**
 * @param clientInfo Identifies the app with the cloud service.
 * @param httpClientOverride Client override for tests.
 * @param rateLimiter Limits the requests of this service, or `null` for no limits.
 * @param tokenRefresher Gets a new token when it expires.
 * @param onTokenRefreshed Callback to persist the new token after a refresh.
 * @param clock Clock to determine whether the token is about to expire.
 */
public abstract class OAuthCloudService internal constructor(
    internal val clientInfo: ClientInfo,
    startToken: CloudAccessToken?,
    private val httpClientOverride: HttpClient?,
    internal val rateLimiter: RateLimiter?,
    tokenRefresher: TokenRefresher?,
    onTokenRefreshed: ((CloudAccessToken) -> Unit)?,
    clock: Clock
) : CloudService {

    private val tokenHolder = TokenHolder(
        startToken = startToken,
        tokenRefresher = tokenRefresher,
        onTokenRefreshed = onTokenRefreshed,
        endpoint = ::requestTokenRefresh,
        clock = clock
    )

    protected abstract val baseUrl: String

    /**
     * Source of the back-off jitter of retried batch entries. Replaced in tests.
     */
    internal var batchRetryRandom: Random = Random.Default

    /**
     * The time to wait before sending rate-limited batch entries again, with jitter so instances
     * that were rate limited at the same moment don't collide again. Returns `null` to stop
     * retrying when no rate limiter is set, or after [RateLimiter.maxRetries] retries, or
     * when it would exceed [RateLimiter.maxRetryDelay].
     */
    internal fun batchRetryBackoff(attempt: Int): Duration? {
        val limiter = rateLimiter ?: return null
        if (attempt >= limiter.maxRetries) return null
        return rateLimitBackoff(attempt, batchRetryRandom).takeIf { it <= limiter.maxRetryDelay }
    }

    protected val ktorfit: Ktorfit by lazy { buildKtorfit(withAuth = true) }

    /**
     * Ktorfit without authentication header, for refreshing the token.
     */
    internal val ktorfitWithoutAuth: Ktorfit by lazy { buildKtorfit(withAuth = false) }

    private fun buildKtorfit(withAuth: Boolean) = ktorfit {
        baseUrl(baseUrl)
        httpClient(
            (httpClientOverride ?: defaultHttpClient).config {
                install(ContentNegotiation) {
                    json(
                        Json {
                            isLenient = true
                            ignoreUnknownKeys = true
                        }
                    )
                }
                if (withAuth) {
                    defaultRequest {
                        val authHeader = getAuthHeader()
                        if (authHeader != null) {
                            header(HttpHeaders.Authorization, authHeader)
                        }
                    }
                }
            }
        )
    }

    /**
     * Gets a new access token using [refreshToken].
     */
    internal abstract suspend fun requestTokenRefresh(
        refreshToken: String,
        clientId: String,
        clientSecret: String?
    ): TokenResponse

    private val callDispatcher = CallDispatcher(
        rateLimiter = rateLimiter,
        authCheck = ::isAuthenticated,
        tokenHolder = tokenHolder,
        responseErrorMapper = { itemId -> errorMapper(itemId) }
    )

    protected abstract val errorMapper: ResponseException.(itemId: String) -> CloudBridgeException

    /**
     * Authenticated client, for requests that are not convenient to use Ktorfit for.
     */
    internal val clientWithAuth: HttpClient
        get() = ktorfit.httpClient

    /**
     * Client without authentication, for pre-authenticated URLs.
     */
    internal val clientWithoutAuth: HttpClient
        get() = httpClientOverride ?: defaultHttpClient

    /**
     * Sets [token] to this service.
     *
     * @param token The access token to use for authentication, or `null` to authenticate a new
     * account with this service.
     */
    public fun setToken(token: CloudAccessToken?) {
        tokenHolder.token = token
    }

    /**
     * Creates a cache of which the value is only reused as long as the token doesn't change.
     */
    internal fun <T : Any> tokenScopedCache() = TokenScopedCache<T> { tokenHolder.token }

    override fun isAuthenticated(): Boolean {
        return tokenHolder.token != null
    }

    /**
     * The token that's currently used for requests.
     */
    internal val currentToken: CloudAccessToken?
        get() = tokenHolder.token

    /**
     * Refreshes the token after a request made with [usedToken] was rejected as unauthorized, for
     * failures inside a response that [tryCall] sees as successful, such as 401 sub-responses of a
     * `$batch` request, where retrying the whole call would resend the sub-requests that already
     * succeeded.
     *
     * @return `true` if a new token is available (refreshed by this or a concurrent call),
     * `false` if it can't be refreshed.
     * @throws CloudBridgeException if refreshing failed.
     */
    internal suspend fun refreshAfterUnauthorized(usedToken: CloudAccessToken): Boolean {
        return tokenHolder.refresh(usedToken)
    }

    private fun getAuthHeader(): String? {
        val token = tokenHolder.token ?: return null
        return token.toAuthHeader()
    }

    private fun CloudAccessToken.toAuthHeader(): String = "Bearer $accessToken"

    /**
     * The token a request was sent with, from its [authHeader]: [currentToken] if the header is of
     * that, otherwise [tokenBeforeSending], which was replaced since. Passing a replaced token to
     * [refreshAfterUnauthorized] doesn't refresh again, so the retry uses the current token.
     *
     * @param tokenBeforeSending [currentToken] right before the request was made.
     */
    internal fun getUsedToken(
        authHeader: String?,
        tokenBeforeSending: CloudAccessToken?
    ): CloudAccessToken? {
        val current = currentToken
        return if (current != null && authHeader == current.toAuthHeader()) {
            current
        } else {
            tokenBeforeSending
        }
    }

    /**
     * Executes [call] through the rate limiter, with retries and token refreshing.
     *
     * @param isWrite Whether [call] writes, so it's limited by [RateLimiter.maxConcurrentWrites].
     */
    protected suspend fun <T> tryCall(
        itemId: String = "unknown",
        isWrite: Boolean = false,
        call: suspend () -> T
    ): T {
        return callDispatcher.tryCall(itemId, isWrite, call)
    }
}