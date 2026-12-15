package app.tellyho.player

import org.junit.Assert.*
import org.junit.Test

class ChannelMatcherTest {
    private fun saved() = Favourite(sourceId = "provider", name = "UK: BBC One FHD", epg = "BBCOne.uk", preferredKey = "old", quality = "fhd", catchup = true, order = 2)
    private fun channel(key: String, name: String, catchup: Int = 0, epg: String = "BBCOne.uk", source: String = "provider") = Channel(id = key, sourceId = source, key = key, name = name, epg = epg, catchupDays = catchup)

    @Test fun replacementPrefersFullHdWithCatchupAndNormalisesProviderLabels() {
        val candidates = listOf(channel("sd", "BBC One SD", 3), channel("fhd-no-catchup", "BBC One FHD"), channel("best", "BBC 1 Full HD", 3))

        val chosen = ChannelMatcher.replacement(saved(), candidates)

        assertEquals("best", chosen?.key)
    }
    @Test fun exactChosenVersionIsKeptWhileAvailable() {
        val chosen = ChannelMatcher.replacement(saved(), listOf(channel("different", "BBC 1 FHD", 7), channel("old", "BBC One FHD", 3)))

        assertEquals("old", chosen?.key)
    }
    @Test fun matchingNeverCrossesProvidersRegionalVersionsOrPlusOneChannels() {
        val candidates = listOf(channel("other", "BBC One FHD", 3, source = "different"), channel("plus", "BBC One +1 FHD", 3), channel("region", "BBC One Scotland FHD", 3), channel("hidden-region", "BBC One FHD", 3, epg = "BBCOneScotland.uk"), channel("hidden-shift", "BBC One FHD", 3, epg = "BBCOnePlus1.uk"))

        assertNull(ChannelMatcher.replacement(saved(), candidates))
    }
    @Test fun anotherExplicitlySavedVersionCannotBeMergedIntoTheSameSlot() {
        assertNull(ChannelMatcher.replacement(saved(), listOf(channel("reserved", "BBC One FHD", 3)), setOf("reserved")))
    }
    @Test fun reusedIdCannotReplaceOneChannelWithAnother() {
        assertNull(ChannelMatcher.replacement(saved(), listOf(channel("old", "BBC Two FHD", 3))))
    }
    @Test fun absentPreferredVersionCanFallBackAndLaterUpgrade() {
        val fallback = ChannelMatcher.replacement(saved(), listOf(channel("hd", "BBC One HD", 3)))
        val returned = ChannelMatcher.replacement(saved().copy(itemId = fallback?.id), listOf(channel("hd", "BBC One HD", 3), channel("fhd", "BBC One FHD", 3)))

        assertEquals("hd", fallback?.key)
        assertEquals("fhd", returned?.key)
    }
    @Test fun catchupUsesProviderTimezoneAndCanSeekAcrossTheWholeProgramme() {
        val start = java.time.Instant.parse("2026-10-24T18:00:00Z").toEpochMilli()
        val programme = Programme("provider", "BBCOne.uk", "Film", start, start + 7_200_000)
        val source = Source("provider", "TV", "xtream", timezone = "Europe/London")
        val connection = Connection("https://provider.example", "user name", "pass/word")

        val (url, offset) = Catchup.url(connection, source, channel("100", "BBC One FHD", 3), programme, 3_600_000, start + 8_000_000)

        assertEquals("https://provider.example/timeshift/user%20name/pass%2Fword/60/2026-10-24:20-00/100.ts", url)
        assertEquals(3_600_000L, offset)
    }
    @Test fun catchupRefusesFutureExpiredAndOtherProviderProgrammes() {
        val now = 1_800_000_000_000L
        val item = channel("one", "BBC One FHD", 3)

        assertFalse(Catchup.available(item, Programme("provider", "BBCOne.uk", "Future", now + 60_000, now + 120_000), now))
        assertFalse(Catchup.available(item, Programme("provider", "BBCOne.uk", "Expired", now - 5 * 86_400_000L, now - 4 * 86_400_000L), now))
        assertFalse(Catchup.available(item, Programme("other", "BBCOne.uk", "Wrong provider", now - 60_000, now + 60_000), now))
    }
    @Test fun connectionAddressesCannotLoadLocalFilesOrJavascript() {
        listOf("file:///etc/passwd", "javascript:alert(1)", "content://private", "https://user:secret@example.com").forEach { address ->
            assertTrue(runCatching { httpUrl(address) }.isFailure)
        }
    }
}
