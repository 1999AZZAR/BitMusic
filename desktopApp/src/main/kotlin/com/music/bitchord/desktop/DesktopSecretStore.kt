package com.music.bitchord.desktop

import com.music.bitchord.desktop.secrets.SecretServiceApi
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.types.Variant
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

/** The platform's own password store, for the credentials this app holds. */
internal object DesktopSecretStore {

    /** Plain-text transport. */
    private const val PLAIN = "plain"

    private const val DEFAULT_COLLECTION = "/org/freedesktop/secrets/aliases/default"

    /**
     * Runs [block] with an open Secret Service session, or returns null.
     *
     * Secret Service is a Linux session-bus API. Elsewhere there is no bus to reach, and the failed
     * connect takes about ten seconds on macOS, which every account switch and sign-out paid.
     */
    private fun <T> withService(
        block: (DBusConnection, SecretServiceApi.Service, DBusPath) -> T?,
    ): T? = if (!DesktopPlatform.isLinux) null else runCatching {
        DBusConnectionBuilder.forSessionBus().withShared(false).build().use { connection ->
            val service = connection.getRemoteObject(
                SecretServiceApi.BUS_NAME,
                SecretServiceApi.SERVICE_PATH,
                SecretServiceApi.Service::class.java,
            )
            val session = service.OpenSession(PLAIN, Variant("")).session
            block(connection, service, session)
        }
    }.getOrElse {
        DesktopTrackLog.log("secret store unavailable: ${it.message}")
        null
    }

    /** The first secret stored under [attributes], as bytes. */
    fun lookup(attributes: Map<String, String>): ByteArray? = when {
        DesktopPlatform.isLinux -> withService { _, service, session ->
            val found = service.SearchItems(attributes)
            val items = buildList {
                addAll(found.unlocked)
                if (found.locked.isNotEmpty()) {
                    runCatching { service.Unlock(found.locked) }.getOrNull()?.let { addAll(it.unlocked) }
                }
            }
            if (items.isEmpty()) return@withService null
            service.GetSecrets(items, session).values.firstOrNull()?.value
        }
        DesktopPlatform.isWindows -> windowsLookup(attributes)
        DesktopPlatform.isMac -> macLookup(attributes)
        else -> null
    }

    /** Stores [secret] under [attributes], replacing whatever was there. */
    fun store(label: String, attributes: Map<String, String>, secret: ByteArray): Boolean = when {
        DesktopPlatform.isLinux -> withService { connection, service, session ->
            val collection = runCatching { service.ReadAlias("default")?.path }
                .getOrNull()
                ?.takeIf { it.isNotBlank() && it != "/" }
                ?: DEFAULT_COLLECTION
            val properties = mapOf<String, Variant<*>>(
                "org.freedesktop.Secret.Item.Label" to Variant(label),
                "org.freedesktop.Secret.Item.Attributes" to Variant(attributes, "a{ss}"),
            )
            val item = connection.getRemoteObject(
                SecretServiceApi.BUS_NAME,
                collection,
                SecretServiceApi.Collection::class.java,
            )
            item.CreateItem(
                properties,
                SecretServiceApi.Secret(session, ByteArray(0), secret, "text/plain; charset=utf8"),
                true,
            )
            true
        } ?: false
        DesktopPlatform.isWindows -> windowsStore(attributes, secret)
        DesktopPlatform.isMac -> macStore(attributes, secret)
        else -> false
    }

    /** Forgets everything stored under [attributes]. */
    fun remove(attributes: Map<String, String>): Boolean = when {
        DesktopPlatform.isLinux -> withService { connection, service, _ ->
            val found = service.SearchItems(attributes)
            (found.unlocked + found.locked).forEach { path ->
                runCatching {
                    connection.getRemoteObject(
                        SecretServiceApi.BUS_NAME,
                        path.path,
                        SecretServiceApi.Item::class.java,
                    ).Delete()
                }
            }
            true
        } ?: false
        DesktopPlatform.isWindows -> {
            DesktopPersistence().saveString(windowsKey(attributes), "")
            true
        }
        DesktopPlatform.isMac -> macRemove(attributes)
        else -> false
    }

    /** Whether a store is actually reachable, for the settings screen to say so. */
    fun isAvailable(): Boolean = when {
        DesktopPlatform.isLinux -> withService { _, _, _ -> true } == true
        DesktopPlatform.isWindows -> true
        DesktopPlatform.isMac -> MAC_SECURITY.exists()
        else -> false
    }

    // ---- Windows: DPAPI under the current user ---------------------------------

    private fun windowsKey(attributes: Map<String, String>) = "secret_" + digest(attributes)

    private fun windowsLookup(attributes: Map<String, String>): ByteArray? = runCatching {
        val encoded = DesktopPersistence().string(windowsKey(attributes), "")
        if (encoded.isBlank()) null
        else DesktopWindowsCrypto.unprotect(Base64.getDecoder().decode(encoded))
    }.getOrNull()

    private fun windowsStore(attributes: Map<String, String>, secret: ByteArray): Boolean = runCatching {
        val sealed = DesktopWindowsCrypto.protect(secret) ?: return false
        DesktopPersistence().saveString(windowsKey(attributes), Base64.getEncoder().encodeToString(sealed))
        true
    }.getOrDefault(false)

    // ---- macOS: the login keychain through the system tool ---------------------

    private fun macAccount(attributes: Map<String, String>) =
        attributes["account"] ?: attributes["application"] ?: digest(attributes)

    private fun macLookup(attributes: Map<String, String>): ByteArray? = runCatching {
        val result = macSecurity(
            "find-generic-password",
            "-a", macAccount(attributes),
            "-s", MAC_SERVICE,
            "-w",
        ) ?: return null
        if (result.first != 0) return null
        Base64.getDecoder().decode(result.second.trim())
    }.getOrNull()

    private fun macStore(attributes: Map<String, String>, secret: ByteArray): Boolean = runCatching {
        val encoded = Base64.getEncoder().encodeToString(secret)
        macSecurity(
            "add-generic-password",
            "-a", macAccount(attributes),
            "-s", MAC_SERVICE,
            "-U",
            "-w", encoded,
        )?.first == 0
    }.getOrDefault(false)

    private fun macRemove(attributes: Map<String, String>): Boolean = runCatching {
        macSecurity(
            "delete-generic-password",
            "-a", macAccount(attributes),
            "-s", MAC_SERVICE,
        )?.first == 0
    }.getOrDefault(false)

    /** Runs `/usr/bin/security`, returning (exit code, stdout), or null on timeout/start failure. */
    private fun macSecurity(vararg arguments: String): Pair<Int, String>? = runCatching {
        if (!MAC_SECURITY.exists()) return null
        val process = ProcessBuilder(listOf(MAC_SECURITY.absolutePath) + arguments)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        process.outputStream.close()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.exitValue() to output
    }.getOrNull()

    private fun digest(attributes: Map<String, String>): String = MessageDigest.getInstance("SHA-256")
        .digest(
            attributes.entries.sortedBy { it.key }
                .joinToString("\u0000") { "${it.key}\u0000${it.value}" }
                .toByteArray(StandardCharsets.UTF_8),
        )
        .joinToString("") { "%02x".format(it) }
        .take(32)

    private val MAC_SERVICE = "BitMusic"
    private val MAC_SECURITY = java.io.File("/usr/bin/security")
}

/**
 * A credential that used to live in plaintext preferences, now held by [DesktopSecretStore].
 *
 * Preferences remain the fallback where there is no keyring, and the plaintext copy is only
 * dropped once the keyring has handed the same value back. A plaintext value is therefore always
 * the newest one. The "in keyring" marker keeps a keyring entry that could not be deleted from
 * signing the listener back in.
 */
internal class DesktopSecretPreference(
    private val key: String,
    private val readPlain: (String) -> String,
    private val writePlain: (String, String) -> Unit,
    private val isInKeyring: (String) -> Boolean,
    private val setInKeyring: (String, Boolean) -> Unit,
    private val lookup: (Map<String, String>) -> ByteArray? = DesktopSecretStore::lookup,
    private val store: (String, Map<String, String>, ByteArray) -> Boolean = DesktopSecretStore::store,
    private val remove: (Map<String, String>) -> Boolean = DesktopSecretStore::remove,
) {
    constructor(key: String, persistence: DesktopPersistence) : this(
        key = key,
        readPlain = { persistence.string(it, "") },
        writePlain = persistence::saveString,
        isInKeyring = { persistence.boolean(it, false) },
        setInKeyring = persistence::saveBoolean,
    )

    // "account" must be unique per credential: it alone names the item on macOS.
    private val attributes = mapOf("application" to "bitchord", "account" to "preference:$key")
    private val marker = "${key}_in_keyring"

    fun load(): String {
        val plain = readPlain(key)
        if (plain.isNotBlank()) {
            save(plain)
            return plain
        }
        if (!isInKeyring(marker)) return ""
        return lookup(attributes)?.toString(Charsets.UTF_8).orEmpty()
    }

    /** Stores [value], or forgets the credential when it is blank. */
    fun save(value: String) {
        if (value.isBlank()) {
            writePlain(key, "")
            setInKeyring(marker, false)
            remove(attributes)
            return
        }
        val secret = value.toByteArray(Charsets.UTF_8)
        val held = store("BitMusic — $key", attributes, secret) && lookup(attributes)?.contentEquals(secret) == true
        setInKeyring(marker, held)
        writePlain(key, if (held) "" else value)
    }
}
