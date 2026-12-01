package dev.slopbot.element.dao

import dev.slopbot.element.model.SlopTemplate

/** The workshop templates (the saved prompts + the overrides), per streamer. */
interface SlopTemplateDao {
    fun findByStreamer(streamer: String): List<SlopTemplate>
    fun find(streamer: String, name: String): SlopTemplate?
    fun put(template: SlopTemplate): SlopTemplate
    fun delete(streamer: String, name: String)
}
