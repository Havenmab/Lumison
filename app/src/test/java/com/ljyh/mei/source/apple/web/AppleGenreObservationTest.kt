package com.ljyh.mei.source.apple.web

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleGenreObservationTest {
    private fun song(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun rawGenresExcludeRootFromIdsButKeepItInOrderedIdsAndParents() {
        val parsed = parseGenreObservationFromSong(
            song(
                """
                {"relationships":{
                   "raw-genres":{"data":[
                     {"type":"genres","id":"17","attributes":{"parentId":"34"}},
                     {"type":"genres","id":"34"}
                   ]},
                   "genres":{"data":[{"type":"genres","id":"14"}]}
                 }}
                """.trimIndent(),
            ),
        ) as GenreObservation.Observed
        assertEquals(setOf(17), parsed.ids)
        assertEquals(listOf("17", "34"), parsed.orderedIds)
        assertEquals(mapOf("17" to "34"), parsed.parentById)
        assertTrue(parsed.complete)
        assertFalse(parsed.fromNameFallback)
    }

    @Test
    fun explicitEmptyGenreDataIsObservedAbsentNotPending() {
        val parsed = parseGenreObservationFromSong(
            song("""{"relationships":{"genres":{"data":[]}}}"""),
        )
        assertTrue(parsed is GenreObservation.Observed)
        parsed as GenreObservation.Observed
        assertTrue(parsed.ids.isEmpty())
        assertTrue(parsed.orderedIds.isEmpty())
        assertTrue(parsed.complete)
        assertFalse(parsed.fromNameFallback)
    }

    @Test
    fun invalidTypeOrIdMarksIncompleteAndExcludesInvalidIds() {
        val parsed = parseGenreObservationFromSong(
            song(
                """
                {"relationships":{"raw-genres":{"data":[
                  {"type":"genres","id":"17"},
                  {"type":"artists","id":"14"},
                  {"type":"genres","id":"abc"},
                  {"id":"21","attributes":{"parentId":"34"}}
                ]}}}
                """.trimIndent(),
            ),
        ) as GenreObservation.Observed
        assertFalse(parsed.complete)
        assertEquals(setOf(17), parsed.ids)
        assertEquals(listOf("17"), parsed.orderedIds)
    }

    @Test
    fun nextLinkMarksGenreObservationIncomplete() {
        val parsed = parseGenreObservationFromSong(
            song(
                """
                {"relationships":{"raw-genres":{
                  "data":[{"type":"genres","id":"17"}],
                  "next":"/v1/catalog/us/songs/1?offset=1"
                }}}
                """.trimIndent(),
            ),
        ) as GenreObservation.Observed
        assertFalse(parsed.complete)
        assertEquals(setOf(17), parsed.ids)
    }

    @Test
    fun emptyRelationshipFallsBackToKnownGenreNames() {
        val parsed = parseGenreObservationFromSong(
            song(
                """
                {"attributes":{"genreNames":["Dance"]},
                 "relationships":{"genres":{"data":[]}}}
                """.trimIndent(),
            ),
        ) as GenreObservation.Observed
        assertTrue(parsed.fromNameFallback)
        assertEquals(setOf(17), parsed.ids)
        assertEquals(listOf("17"), parsed.orderedIds)
        assertTrue(parsed.complete)
    }

    @Test
    fun unmappedNonEmptyGenreNamesStayPending() {
        val parsed = parseGenreObservationFromSong(
            song(
                """
                {"attributes":{"genreNames":["Unmapped Genre Name 999"]},
                 "relationships":{"genres":{"data":[]}}}
                """.trimIndent(),
            ),
        )
        assertEquals(GenreObservation.Pending, parsed)
    }

    @Test
    fun nullSongReturnsNull() {
        assertNull(parseGenreObservationFromSong(null))
    }
}
