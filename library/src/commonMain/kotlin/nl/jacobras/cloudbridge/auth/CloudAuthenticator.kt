package nl.jacobras.cloudbridge.auth

import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import net.thauvin.erik.urlencoder.UrlEncoderUtil
import nl.jacobras.cloudbridge.CloudBridgeException
import nl.jacobras.cloudbridge.persistence.librarySettings
import nl.jacobras.cloudbridge.security.SecurityUtil
import nl.jacobras.cloudbridge.util.isFatal

internal abstract class CloudAuthenticator(
    private val clientId: String,
    private val redirectUri: String
) {
    protected abstract val baseUrl: String
    protected abstract val scope: String
    protected abstract val responseType: String

    /**
     * Extra query parameters to add to the authorization URI.
     */
    protected open val extraParams: Map<String, String> = emptyMap()

    /**
     * Builds an authorization URI. Navigate the user to this URI to
     * start the authorization flow.
     */
    protected fun buildUri(codeChallenge: String): String {
        val encodedRedirectUri = UrlEncoderUtil.encode(redirectUri)

        return buildString {
            append(baseUrl)
            append("?client_id=$clientId")
            append("&response_type=$responseType")
            append("&redirect_uri=$encodedRedirectUri")

            if (scope.isNotEmpty()) {
                val encodedScope = UrlEncoderUtil.encode(scope)
                append("&scope=$encodedScope")
            }

            if (codeChallenge.isNotEmpty()) {
                append("&code_challenge=$codeChallenge")
                append("&code_challenge_method=S256")
            }

            for ((key, value) in extraParams) {
                append("&$key=${UrlEncoderUtil.encode(value)}")
            }
        }
    }
}

/**
 * Authenticator using Implicit Flow.
 *
 * https://www.oauth.com/oauth2-servers/single-page-apps/implicit-flow/
 */
internal abstract class ImplicitAuthenticator(
    clientId: String,
    redirectUri: String
) : CloudAuthenticator(
    clientId = clientId,
    redirectUri = redirectUri
) {
    override val responseType: String = "token"

    fun buildImplicitFlowUri(): String = buildUri(codeChallenge = "")
}

/**
 * Authenticator using PKCE flow.
 *
 * https://www.oauth.com/oauth2-servers/pkce/
 */
internal abstract class PkceAuthenticator(
    clientId: String,
    redirectUri: String,
    protected val codeVerifier: String
) : CloudAuthenticator(
    clientId = clientId,
    redirectUri = redirectUri
) {
    override val responseType: String = "code"
    private val codeChallenge = SecurityUtil.buildCodeChallenge(codeVerifier)

    init {
        require(clientId.isNotEmpty()) { "Client ID cannot be empty" }
        require(redirectUri.isNotEmpty()) { "Redirect URI cannot be empty" }
        require(codeVerifier.isNotEmpty()) { "codeVerifier cannot be empty" }
    }

    fun buildPkceUri(): String = buildUri(codeChallenge = codeChallenge)

    /**
     * Exchanges the authorization [code] for a token. Clears the stored code verifier afterwards.
     *
     * @throws CloudBridgeException
     */
    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    suspend fun exchangeCodeForToken(code: String): CloudAccessToken {
        try {
            return requestToken(code)
        } catch (e: ResponseException) {
            throw when (e.response.status) {
                HttpStatusCode.BadRequest,
                HttpStatusCode.Unauthorized -> CloudBridgeException.NotAuthenticatedException(e)
                else -> CloudBridgeException.Unknown(e)
            }
        } catch (e: IOException) {
            throw CloudBridgeException.ConnectionException(e)
        } catch (e: CloudBridgeException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw if (e.isFatal()) e else CloudBridgeException.Unknown(e)
        } finally {
            librarySettings.codeVerifier = null
        }
    }

    /**
     * Exchanges the authorization [code] for an OAuth token.
     */
    protected abstract suspend fun requestToken(code: String): CloudAccessToken
}