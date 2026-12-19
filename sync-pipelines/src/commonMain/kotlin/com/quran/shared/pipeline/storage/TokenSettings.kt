package com.quran.shared.pipeline.storage

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import org.publicvalue.multiplatform.oidc.tokenstore.SettingsKey
import org.publicvalue.multiplatform.oidc.tokenstore.SettingsStore
import org.publicvalue.multiplatform.oidc.tokenstore.SettingsTokenStore
import org.publicvalue.multiplatform.oidc.tokenstore.TokenStore
import org.publicvalue.multiplatform.oidc.types.remote.AccessTokenResponse

/**
 * oidc-tokenstore 0.18.4 prints caught exception messages to stdout, bypassing the app's logger.
 * Keep its storage format, locking and migration, but keep private errors out of its catch blocks.
 */
internal fun tokenStore(settings: SettingsStore): TokenStore = SettingsTokenStore(TokenSettings(settings))

private class TokenSettings(private val delegate: SettingsStore) : SettingsStore {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun get(key: String): String? {
        val value = withoutDetails { delegate.get(key) } ?: return null
        if (key != SettingsKey.TOKENS.name) return value
        // Decode once before the library does. Its parser error can quote the token JSON. On malformed
        // data it normally treats the record as absent and tries the legacy keys, so do the same here.
        return try {
            json.decodeFromString<AccessTokenResponse>(value).let { value }
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun put(key: String, value: String) = withoutDetails { delegate.put(key, value) }

    override suspend fun remove(key: String) = withoutDetails { delegate.remove(key) }

    override suspend fun clear() = withoutDetails { delegate.clear() }

    private inline fun <T> withoutDetails(block: () -> T): T = try {
        block()
    } catch (_: CancellationException) {
        throw CancellationException("Token storage cancelled")
    } catch (_: Exception) {
        throw IllegalStateException("Token storage failed")
    }
}
