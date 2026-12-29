package dev.mirutime.app.features.settings.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSettingsTest {

    private val json = Json { encodeDefaults = true }

    @Test
    fun `glossary is enabled by default`() {
        assertTrue(PersistedSettings().glossaryEnabled)
    }

    @Test
    fun `legacy backup without page delay decodes to the default`() {
        val encoded = BackupJson.encodeToString(PersistedSettings.serializer(), PersistedSettings())
        val fields = BackupJson.parseToJsonElement(encoded).jsonObject
        assertTrue("downloadPageDelayMs" in fields)

        val legacy = JsonObject(fields - "downloadPageDelayMs")
        val decoded = BackupJson.decodeFromString(
            PersistedSettings.serializer(),
            legacy.toString(),
        )

        assertEquals(250, decoded.downloadPageDelayMs)
    }

    @Test
    fun `legacy backup without plugin delay maps decodes to empty`() {
        val encoded = BackupJson.encodeToString(PersistedSettings.serializer(), PersistedSettings())
        val fields = BackupJson.parseToJsonElement(encoded).jsonObject
        assertTrue("downloadDelayBySource" in fields)
        assertTrue("chapterOpenDelayBySource" in fields)
        assertTrue("delayJitterPercent" in fields)
        assertTrue("downloadJitterBySource" in fields)

        val legacy = JsonObject(
            fields - "downloadDelayBySource" - "chapterOpenDelayBySource" -
                "delayJitterPercent" - "downloadJitterBySource",
        )
        val decoded = BackupJson.decodeFromString(
            PersistedSettings.serializer(),
            legacy.toString(),
        )

        assertEquals(emptyMap<String, Int>(), decoded.downloadDelayBySource)
        assertEquals(emptyMap<String, Int>(), decoded.chapterOpenDelayBySource)
        assertEquals(DefaultDelayJitterPercent, decoded.delayJitterPercent)
        assertEquals(emptyMap<String, Int>(), decoded.downloadJitterBySource)
    }

    @Test
    fun `jitter settings survive a backup round trip`() {
        val settings = PersistedSettings(
            delayJitterPercent = 40,
            downloadJitterBySource = mapOf("wtr-lab" to 0, "other" to 50),
        )

        val decoded = BackupJson.decodeFromString(
            PersistedSettings.serializer(),
            BackupJson.encodeToString(PersistedSettings.serializer(), settings),
        )

        assertEquals(40, decoded.delayJitterPercent)
        assertEquals(settings.downloadJitterBySource, decoded.downloadJitterBySource)
    }

    @Test
    fun `plugin delay maps survive a backup round trip`() {
        val settings = PersistedSettings(
            downloadDelayBySource = mapOf("wtr-lab" to 0, "other" to 3_000),
            chapterOpenDelayBySource = mapOf("wtr-lab" to 1_500),
        )

        val decoded = BackupJson.decodeFromString(
            PersistedSettings.serializer(),
            BackupJson.encodeToString(PersistedSettings.serializer(), settings),
        )

        assertEquals(settings.downloadDelayBySource, decoded.downloadDelayBySource)
        assertEquals(settings.chapterOpenDelayBySource, decoded.chapterOpenDelayBySource)
    }

    @Test
    fun `plugin kv merge keeps existing and lets the archive win on conflicts`() {
        val merged = mergePluginKv(
            existing = mapOf("a:1" to "old", "keep:me" to "yes"),
            backup = mapOf("a:1" to "archive", "b:2" to "new"),
        )

        assertEquals(
            mapOf("a:1" to "archive", "keep:me" to "yes", "b:2" to "new"),
            merged,
        )
    }

    @Test
    fun `folder merge unions without duplicates`() {
        assertEquals(
            setOf("a", "b", "c"),
            mergeFolders(listOf("a", "b"), listOf("b", "c")),
        )
    }

    @Test
    fun `plugin kv backup round-trips`() {
        val backup = PluginKvBackup(
            mapOf(
                "wtr:mode" to "ai",
                "repo:url" to "https://example.test/repo",
                "enabled:p1" to "true",
            ),
        )

        val decoded = json.decodeFromString(
            PluginKvBackup.serializer(),
            json.encodeToString(PluginKvBackup.serializer(), backup),
        )

        assertEquals(backup, decoded)
    }

    @Test
    fun `local sources backup round-trips`() {
        val backup = LocalSourcesBackup(
            books = listOf("content://tree/books"),
            manga = listOf("content://tree/manga"),
            registry = mapOf("id:abc" to "content://tree/file", "uri:abc" to "content://tree/file"),
        )

        val decoded = json.decodeFromString(
            LocalSourcesBackup.serializer(),
            json.encodeToString(LocalSourcesBackup.serializer(), backup),
        )

        assertEquals(backup, decoded)
    }
}
