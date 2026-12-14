package com.orbising.orbis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** FT-G03: prevent sticky broad subscriptions after a view closes, including a
 * close within the ordinary refresh throttle; independent owners remain active. */
class ModelInterestsTest {
    // SC-06: periodic demand must not replace the original catalog read during its
    // one-retry window; settled reads return to the ordinary refresh throttle.
    @Test fun `pending catalog version reads merge through the original deadline`() {
        val read = AgentStateRead("host", "host", setOf("catalog"), sentAt = 0)
        assertTrue(read.matchesInterest(listOf("catalog"), 25_000))
        assertTrue(read.matchesInterest(listOf("catalog"), 44_999))
        assertFalse(read.matchesInterest(listOf("catalog"), 45_000))
        assertFalse(read.copy(pendingDomains = emptySet()).matchesInterest(listOf("catalog"), 25_000))
        assertFalse(read.matchesInterest(listOf("catalog", "providers"), 25_000))
    }
    // FT-G04: only an explicit unsupported read format or unconfirmed response
    // retries in the released shape; business failures remain real failures.
    @Test fun `compact selection can fall back once without masking real errors`() {
        val read = AgentStateRead("key", "agent", setOf("identity"), stateFormat = "compact-v1")
        fun message(text: String) = Json.parseToJsonElement(text).jsonObject
        assertTrue(read.needsLegacyRetry(message("""{"type":"protocol.error","code":"invalid_request"}""")))
        assertTrue(read.needsLegacyRetry(message("""{"type":"agent.state.snapshot"}""")))
        assertFalse(read.needsLegacyRetry(message("""{"type":"agent.state.snapshot","stateFormat":"compact-v1"}""")))
        assertFalse(read.needsLegacyRetry(message("""{"type":"protocol.error","code":"model_subscription_limit"}""")))
        assertFalse(read.copy(stateFormat = null).needsLegacyRetry(message("""{"type":"protocol.error","code":"invalid_request"}""")))
    }

    private fun domains(value: ModelInterests, runtime: String = "r") =
        value.domains(runtime, HOME_AGENT_MODEL_DOMAINS, AGENT_MODEL_DOMAINS)

    @Test fun `home retains decision facts and close target without unused domains`() {
        assertEquals(listOf("identity", "execution", "interactions", "capabilities"), domains(ModelInterests()))
        assertEquals(listOf("identity", "capabilities"), IDLE_HOME_AGENT_MODEL_DOMAINS)
        assertEquals(listOf("identity", "backends", "catalog", "providers"), HOME_HOST_MODEL_DOMAINS)
        val chat = ModelInterests().replacing("r", "chat", CHAT_AGENT_MODEL_DOMAINS.toSet())
        assertTrue(domains(chat).containsAll(listOf("delivery", "model", "context", "permissions")))
        assertFalse(domains(chat).any { it in listOf("records", "resources", "artifacts", "workspaceRef") })
    }

    @Test fun `startup prefers selected and active routes before idle metadata`() {
        val idle = RuntimeSummary("idle", "Idle", "/repo", "unknown", "idle-session")
        val hinted = idle.copy(runtimeId = "hinted", sessionId = "hinted-session")
        val selected = idle.copy(runtimeId = "selected", sessionId = "selected-session")
        val waiting = idle.copy(runtimeId = "waiting", sessionId = "waiting-session", status = "waiting_local_interaction")
        val state = RemoteState(selectedRuntimeId = "selected",
            runtimes = listOf(idle, hinted, selected, waiting).associateBy { it.runtimeId })
        val (active, quiet) = state.homeModelTargets(setOf("hinted"))
        assertEquals(listOf("hinted", "selected", "waiting"), active.map { it.runtimeId })
        assertEquals(listOf("idle"), quiet.map { it.runtimeId })
    }

    @Test fun `releasing one owner retains another and cannot affect a different runtime`() {
        val interests = ModelInterests().replacing("r", "chat", CHAT_AGENT_MODEL_DOMAINS.toSet())
            .replacing("r", "inspector", setOf("records")).replacing("other", "chat", setOf("context"))
        val released = interests.replacing("r", "chat", emptySet())
        assertTrue("records" in domains(released))
        assertFalse("context" in domains(released))
        assertTrue("context" in domains(released, "other"))
        assertEquals(HOME_AGENT_MODEL_DOMAINS, domains(released.replacing("r", "inspector", emptySet())))
        assertEquals(HOME_AGENT_MODEL_DOMAINS, domains(ModelInterests())) // a different Host connection
    }

    @Test fun `narrowing a recent subscription bypasses the refresh throttle`() {
        val broad = AgentStateRead("key", "agent", (HOME_AGENT_MODEL_DOMAINS + CHAT_AGENT_MODEL_DOMAINS).toSet(), sentAt = 1_000)
        assertFalse(broad.matchesInterest(HOME_AGENT_MODEL_DOMAINS, 1_001))
        assertTrue(broad.matchesInterest(HOME_AGENT_MODEL_DOMAINS + CHAT_AGENT_MODEL_DOMAINS, 1_001))
        assertFalse(broad.matchesInterest(HOME_AGENT_MODEL_DOMAINS + CHAT_AGENT_MODEL_DOMAINS, 15_000))
    }
}
