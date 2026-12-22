package io.github.chronosauros.contour.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.*

class ProfileSearchTest {
    @Test
    fun truthTable() {
        val text = checkNotNull(javaClass.getResource("/profile-search.json")).readText()
        val table = Json.parseToJsonElement(text).jsonObject
        val profiles = Json.decodeFromJsonElement<List<SearchProfile>>(table.getValue("profiles"))
        val queries = table.getValue("queries").jsonObject
        for ((query, expected) in queries) {
            assertEquals(expected, Json.encodeToJsonElement(searchProfiles(query, profiles)), query)
        }
        println("Profile search: ${queries.size} queries, ${profiles.size} profiles")
    }
}
