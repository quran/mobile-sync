package com.quran.shared.auth.model

import com.quran.shared.auth.BuildKonfig

enum class AuthEnvironment(val baseUrl: String) {
    PRELIVE(baseUrl = "https://prelive-oauth2.quran.foundation"),
    PRODUCTION(baseUrl = "https://oauth2.quran.foundation")
}

data class AuthConfig(
    val environment: AuthEnvironment = defaultAuthEnvironment(),
    val clientId: String,
    val clientSecret: String? = null,
    val redirectUri: String = "com.quran.oauth://callback",
    val postLogoutRedirectUri: String = "com.quran.oauth://callback",
    val scopes: List<String> = listOf("openid", "offline_access", "content", "user", "bookmark", "sync", "collection", "reading_session", "preference", "note")
) {
    init {
        require(clientId.isNotBlank()) {
            "Auth clientId must be provided by the consuming app."
        }
        require(clientSecret == null || clientSecret.isNotBlank()) {
            "Auth clientSecret must be null or non-blank."
        }
    }

    val baseUrl: String = environment.baseUrl
    // Start on the same site as hosted login so the browser skips the cross-site redirect.
    val authorizationEndpoint = when (environment) {
        AuthEnvironment.PRELIVE -> "https://prelive-oauth2.quran.com/oauth2/auth"
        AuthEnvironment.PRODUCTION -> "https://oauth2.quran.com/oauth2/auth"
    }
    val tokenEndpoint = "$baseUrl/oauth2/token"
    val endSessionEndpoint = "$baseUrl/oauth2/sessions/logout"
    val revocationEndpoint = "$baseUrl/oauth2/revoke"
}

fun defaultAuthEnvironment(): AuthEnvironment {
    return if (BuildKonfig.IS_DEBUG) AuthEnvironment.PRELIVE else AuthEnvironment.PRODUCTION
}
