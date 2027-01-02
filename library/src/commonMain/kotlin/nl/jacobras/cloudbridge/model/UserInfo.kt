package nl.jacobras.cloudbridge.model

public data class UserInfo(
    val name: String?,
    val emailAddress: String?,
    /**
     * The preferred way to identify the user, as [emailAddress] can change. Only unique within
     * one service. Always `null` for WebDAV.
     */
    val accountId: String?
)
