package com.varun.obsidian.features.search

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import com.varun.obsidian.core.components.ObsidianSearchBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ObsidianSearchBarTest {

    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun idle_empty_query_shows_hint_and_voice_search_button() {
        composeTestRule.setContent {
            ObsidianSearchBar(
                query = "",
                onQueryChange = {},
                voiceSearchState = VoiceSearchState.Idle
            )
        }

        composeTestRule.onNodeWithText("Search Music, Artists, Albums...").assertExists()
        composeTestRule.onNodeWithContentDescription("Voice Search").assertExists()
    }

    @Test
    fun text_entered_shows_query_and_clear_button_hides_voice_search() {
        composeTestRule.setContent {
            ObsidianSearchBar(
                query = "Bohemian Rhapsody",
                onQueryChange = {},
                voiceSearchState = VoiceSearchState.Idle
            )
        }

        composeTestRule.onNodeWithText("Bohemian Rhapsody").assertExists()
        composeTestRule.onNodeWithContentDescription("Clear").assertExists()
        composeTestRule.onNodeWithContentDescription("Voice Search").assertDoesNotExist()
    }

    @Test
    fun microphone_button_click_calls_onVoiceSearchClick() {
        var voiceClicked = false

        composeTestRule.setContent {
            ObsidianSearchBar(
                query = "",
                onQueryChange = {},
                onVoiceSearchClick = { voiceClicked = true },
                voiceSearchState = VoiceSearchState.Idle
            )
        }

        composeTestRule.onNodeWithContentDescription("Voice Search").performClick()
        assertTrue("Clicking mic button should invoke onVoiceSearchClick callback", voiceClicked)
    }

    @Test
    fun clear_button_click_calls_onClearClick() {
        var clearClicked = false

        composeTestRule.setContent {
            ObsidianSearchBar(
                query = "Bohemian Rhapsody",
                onQueryChange = {},
                onClearClick = { clearClicked = true },
                voiceSearchState = VoiceSearchState.Idle
            )
        }

        composeTestRule.onNodeWithContentDescription("Clear").performClick()
        assertTrue("Clicking clear button should invoke onClearClick callback", clearClicked)
    }

    @Test
    fun listening_with_partial_text_shows_partial_text() {
        composeTestRule.setContent {
            ObsidianSearchBar(
                query = "",
                onQueryChange = {},
                voiceSearchState = VoiceSearchState.Listening("Imagine")
            )
        }

        composeTestRule.onNodeWithText("Imagine").assertExists()
    }

    @Test
    fun listening_with_empty_text_shows_listening_hint() {
        composeTestRule.setContent {
            ObsidianSearchBar(
                query = "",
                onQueryChange = {},
                voiceSearchState = VoiceSearchState.Listening("")
            )
        }

        composeTestRule.onNodeWithText("Listening...").assertExists()
    }

    @Test
    fun ime_search_action_calls_onSearch_with_query() {
        var submittedQuery = ""

        composeTestRule.setContent {
            ObsidianSearchBar(
                query = "Starboy",
                onQueryChange = {},
                onSearch = { submittedQuery = it },
                voiceSearchState = VoiceSearchState.Idle
            )
        }

        composeTestRule.onNode(hasSetTextAction()).performImeAction()
        assertEquals("Starboy", submittedQuery)
    }
}
