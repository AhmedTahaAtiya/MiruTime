package dev.mirutime.app.features.translation.ui

import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.data.TranslationConfig
import dev.mirutime.app.features.translation.data.BookMetadataTranslation
import dev.mirutime.app.features.translation.data.MetadataConfig
import dev.mirutime.app.features.translation.data.MetadataTranslationStatus
import dev.mirutime.app.features.translation.data.TitleSurface
import dev.mirutime.app.features.translation.data.metadataConfigFor
import dev.mirutime.data.library.libraryBookKey
import dev.mirutime.translator.ProviderId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TranslatedTitlesTest {
    private val oneUrl = "fake://lib/one"
    private val twoUrl = "fake://lib/two"
    private val one = libraryBookKey("lib", oneUrl)
    private val two = libraryBookKey("lib", twoUrl)

    @Before
    @After
    fun cleanup() {
        AppSettings.novelTranslation.remove(one)
        AppSettings.novelTranslation.remove(two)
    }

    private fun config(
        enabled: Boolean = true,
        full: Boolean = true,
        hideLibrary: Boolean = false,
        hideHistory: Boolean = false,
    ) = TranslationConfig(
        enabled = enabled,
        source = "en",
        target = "ru",
        provider = "GOOGLE_PA",
        full = full,
        hideLibrary = hideLibrary,
        hideHistory = hideHistory,
    )

    private fun items(vararg item: TitleItem) = item.toList()

    @Test
    fun `hidden library surface yields no job`() {
        AppSettings.novelTranslation[one] = config(hideLibrary = true)

        assertTrue(titleJobsFor(items(TitleItem(one, "One")), TitleSurface.Library).isEmpty())
    }

    @Test
    fun `hidden history surface keeps the library job`() {
        AppSettings.novelTranslation[one] = config(hideHistory = true)
        val items = items(TitleItem(one, "One"))

        assertTrue(titleJobsFor(items, TitleSurface.History).isEmpty())
        assertEquals(1, titleJobsFor(items, TitleSurface.Library).size)
    }

    @Test
    fun `standard scope yields no metadata job`() {
        AppSettings.novelTranslation[one] = config(full = false)

        assertTrue(titleJobsFor(items(TitleItem(one, "One")), TitleSurface.Library).isEmpty())
    }

    @Test
    fun `books sharing a config produce jobs carrying the same config`() {
        AppSettings.novelTranslation[one] = config()
        AppSettings.novelTranslation[two] = config()

        val jobs = titleJobsFor(
            items(TitleItem(one, "One"), TitleItem(two, "Two")),
            TitleSurface.Library,
        )

        assertEquals(2, jobs.size)
        assertEquals(jobs[0].config, jobs[1].config)
        assertEquals(listOf(one, two), jobs.map { it.bookKey })
    }

    @Test
    fun `blank title is skipped`() {
        AppSettings.novelTranslation[one] = config()

        assertTrue(
            titleJobsFor(items(TitleItem(one, "  ")), TitleSurface.Library).isEmpty(),
        )
    }

    private fun entry(config: MetadataConfig, title: String?) = BookMetadataTranslation(
        config = config,
        status = MetadataTranslationStatus.Ready,
        title = title,
    )

    @Test
    fun `opened book header reads the translated title`() {
        AppSettings.novelTranslation[one] = config()
        val config = metadataConfigFor(one)!!

        assertEquals(
            "Перевод",
            translatedBookTitle(mapOf(one to entry(config, "Перевод")), one),
        )
    }

    @Test
    fun `a stale config, a blank title or no entry keeps the source title`() {
        AppSettings.novelTranslation[one] = config()
        val config = metadataConfigFor(one)!!

        assertNull(
            translatedBookTitle(
                mapOf(one to entry(config.copy(provider = ProviderId.DEEPL), "Перевод")),
                one,
            ),
        )
        assertNull(translatedBookTitle(mapOf(one to entry(config, "  ")), one))
        assertNull(translatedBookTitle(emptyMap(), one))
    }

    @Test
    fun `a full row does not paint the header after the switch to standard`() {
        AppSettings.novelTranslation[one] = config()
        val full = metadataConfigFor(one)!!
        AppSettings.novelTranslation[one] = config(full = false)

        assertNull(translatedBookTitle(mapOf(one to entry(full, "Перевод")), one))
    }

    @Test
    fun `stored titles cover only books whose FULL row still matches`() {
        AppSettings.novelTranslation[one] = config()
        AppSettings.novelTranslation[two] = config()
        val oneConfig = metadataConfigFor(one)!!

        val titles = storedBookTitles(
            mapOf(
                one to entry(oneConfig, "Перевод"),
                // A blank stored title is no title.
                two to entry(oneConfig, "  "),
            ),
            items(TitleItem(one, "One"), TitleItem(two, "Two")),
        )

        assertEquals(mapOf(one to "Перевод"), titles)
    }
}
