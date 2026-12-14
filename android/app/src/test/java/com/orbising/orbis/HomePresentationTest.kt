// Orbis 测试用途（场景与判定见本文件断言）：
// - MOT-21 / SC43（MOT-21、SC43、R55、S18、V13、V18）
package com.orbising.orbis

import org.junit.Assert.*
import org.junit.Test

class HomePresentationTest {
    @Test fun authenticatedDirectoryPublishesBeforeAnyAgentRead() {
        val f = HomeLoadingFixture()
        assertTrue(f.state.homeRuntimesLoading)
        f.directory(f.runtime("a"), f.runtime("b"))
        assertEquals(2, f.state.homeCards.size)
        assertTrue(f.state.homeCards.all { it.runtime.status == "unknown" })
        assertEquals(HomeSyncStatus.Idle, f.state.homeSyncStatus)
        f.beginRead("a"); f.beginRead("b")
        f.facts("a", setOf("identity", "execution"), phase = "running")
        assertEquals(listOf("running", "unknown"), f.state.homeCards.map { it.runtime.status })
    }

    @Test fun emptyStateRequiresAnAuthenticatedDirectory() {
        val f = HomeLoadingFixture()
        f.receive("""{"type":"device.ready","runtimes":[]}""", channel = null)
        assertTrue(f.state.homeRuntimesLoading)
        f.directory()
        assertFalse(f.state.homeRuntimesLoading)
        assertEquals(emptyList<HomeRuntimeCard>(), f.state.homeSnapshot)
    }

    @Test fun refreshPublishesEachCardWithoutWaitingForOtherReads() {
        val f = HomeLoadingFixture(); f.complete("a", "b")
        val before = f.state.homeCards.single { it.runtime.runtimeId == "b" }
        f.beginRead("a"); f.beginRead("b")
        f.facts("a", setOf("identity", "execution"), title = "更新后的完整会话", phase = "running", revision = 2)
        assertEquals("更新后的完整会话", f.state.homeCards.first { it.runtime.runtimeId == "a" }.title)
        assertEquals(before, f.state.homeCards.single { it.runtime.runtimeId == "b" })
        assertFalse(f.state.homeRuntimesUpdating)
    }

    @Test fun duplicateTransportMetadataCannotEraseCommittedIdentity() {
        val f = HomeLoadingFixture(); f.complete("a")
        val before = f.state.homeCards
        f.directory(f.runtime("a"))
        assertEquals(before, f.state.homeCards)
        assertFalse(f.state.homeRuntimesUpdating)
        f.receive("""{"type":"runtime.online","runtime":{"runtimeId":"a","sessionId":"session-a","name":"Agent","cwd":"","status":"unknown"}}""")
        f.receive("""{"type":"runtime.event","runtimeId":"a","sequence":1,"event":{"type":"runtime.metadata","metadata":{"runtimeId":"a","sessionId":"session-a","name":"Agent","cwd":"","status":"unknown"}}}""")
        assertEquals(before, f.state.homeCards)
        assertFalse(f.state.homeRuntimesUpdating)
    }

    @Test fun replacementPublishesItsOwnRouteWithoutReusingTheOldIdentity() {
        val f = HomeLoadingFixture(); f.complete("a")
        val before = f.state.homeCards.single()
        f.receive("""{"type":"runtime.online","runtime":{"runtimeId":"a","sessionId":"replacement","name":"Agent","cwd":"","status":"unknown"}}""")
        assertEquals("replacement", f.state.homeCards.single().runtime.sessionId)
        assertFalse(f.state.homeCardIsCurrent(before))
        f.beginRead("a"); f.facts("a", title = "替换完成")
        assertEquals("替换完成", f.state.homeCards.single().title)
        assertTrue(f.state.homeCardIsCurrent(f.state.homeCards.single()))
    }

    @Test fun reconnectKeepsCardsUntilTheNewDirectoryArrives() {
        val f = HomeLoadingFixture(); f.complete("a")
        val before = f.state.homeCards
        f.state = f.state.markReconnecting()
        assertEquals(before, f.state.homeCards)
        f.state = f.state.copy(e2eReady = true)
        assertTrue(f.state.homeRuntimesUpdating)
        f.directory(f.runtime("a"), epoch = "new-epoch")
        assertFalse(f.state.homeRuntimesUpdating)
        f.receive("""{"type":"runtime.offline","runtimeId":"a"}""")
        assertTrue(f.state.homeCards.isEmpty())
    }

    @Test fun individualReadFailuresAndTimeoutsDoNotBlockTheDirectory() {
        val f = HomeLoadingFixture(); f.complete("a", "b")
        val before = f.state.homeCards
        val request = f.beginRead("b")
        f.receive("""{"type":"protocol.error","code":"session_request_failed","requestId":"$request","message":"读取失败"}""")
        assertNull(f.state.homeRuntimesError)
        assertEquals(before, f.state.homeCards)
        val retry = f.beginRead("b")
        assertNull(f.state.homeRuntimesError)
        f.state = f.state.failHomeRead(retry, "会话读取超时，请重试")
        assertNull(f.state.homeRuntimesError)
        f.facts("b", title = "已恢复", revision = 2)
        assertEquals("已恢复", f.state.homeCards.single { it.runtime.runtimeId == "b" }.title)
        assertFalse(f.state.homeRuntimesUpdating)
    }

    @Test fun syncStatusFollowsProgressAndFailureWithoutAnotherSource() {
        val f = HomeLoadingFixture()
        assertEquals(HomeSyncStatus.Syncing, f.state.homeSyncStatus)
        f.complete("a")
        assertEquals(HomeSyncStatus.Idle, f.state.homeSyncStatus)
        val disconnected = f.state.markReconnecting().copy(connection = RelayConnection.OFFLINE)
        assertEquals(HomeSyncStatus.Failed("电脑未连接，请重试"), disconnected.homeSyncStatus)
        assertFalse(f.state.homeRuntimesLoading)
        f.beginRead("a"); f.facts("a", revision = 2)
        assertEquals(HomeSyncStatus.Idle, f.state.homeSyncStatus)
    }

    @Test fun unknownInteractionDataLeavesTheRoutableCardVisible() {
        val f = HomeLoadingFixture(); f.directory(f.runtime("a")); f.beginRead("a")
        f.facts("a", setOf("identity", "execution"))
        f.facts("a", setOf("interactions"), completeness = "partial", projectionComplete = false)
        assertFalse(f.state.homeCards.single().hasPendingInteraction)
        assertNull(f.state.homeRuntimesError)
        f.facts("a", setOf("interactions"), revision = 2, availability = "unknown")
        assertEquals(1, f.state.homeCards.size)
        f.facts("a", setOf("interactions"), revision = 3)
        assertEquals(1, f.state.homeCards.size)
    }

    @Test fun newDesktopCodexSessionIsVisibleBeforeItsSplitModelReadCompletes() {
        val f = HomeLoadingFixture(); f.complete("existing")
        val id = "codex-desktop:new-thread"
        f.receive("""{"type":"runtime.online","runtime":{"runtimeId":"$id","sessionId":"$id","name":"Agent","cwd":"","status":"unknown"}}""")
        f.beginRead(id, agentKind = null)
        assertEquals(2, f.state.homeCards.size)
        assertEquals(HomeSyncStatus.Idle, f.state.homeSyncStatus)
        f.facts(id, setOf("execution"), agentKind = "codexDesktop")
        f.facts(id, setOf("identity"), agentKind = "codexDesktop")
        f.facts(id, setOf("interactions"), availability = "unknown", agentKind = "codexDesktop")
        assertEquals(HomeSyncStatus.Idle, f.state.homeSyncStatus)
        f.facts(id, setOf("interactions"), revision = 2, agentKind = "codexDesktop")
        assertEquals(HomeSyncStatus.Idle, f.state.homeSyncStatus)
        assertEquals(2, f.state.homeCards.size)
        assertEquals("codexDesktop", f.state.homeCards.single { it.runtime.runtimeId == id }.runtime.agentKind)

        f.beginRead(id, agentKind = "codexDesktop")
        f.facts(id, revision = 2, agentKind = "codexDesktop")
        assertEquals(HomeSyncStatus.Idle, f.state.homeSyncStatus)
        assertEquals(2, f.state.homeCards.size)
    }
    @Test fun retainedCardsRemainInteractiveDuringReadsButRejectReplacementAndDisconnect() {
        val f = HomeLoadingFixture(); f.complete("a", "b")
        val card = f.state.homeCards.first { it.runtime.runtimeId == "a" }
        f.state = f.state.copy(homeDirectoryReceived = false)
        f.beginRead("a")
        assertEquals(HomeSyncStatus.Syncing, f.state.homeSyncStatus)
        assertTrue(f.state.homeCardIsCurrent(card))
        assertFalse(f.state.copy(e2eReady = false).homeCardIsCurrent(card))
        assertFalse(f.state.copy(runtimes = f.state.runtimes - "a").homeCardIsCurrent(card))
        val replacement = f.state.runtimes.getValue("a").copy(sessionId = "replacement")
        assertFalse(f.state.copy(runtimes = f.state.runtimes + ("a" to replacement)).homeCardIsCurrent(card))
    }

    @Test fun meaningfulActivityUsesRealTurnTimesButNotToolOnlyDeltas() {
        val runtime = RuntimeSummary("runtime", "Codex", "C:/Projects/Orbis", "running", sessionId = "session")
        val state = RemoteState(
            sessions = mapOf("session" to SessionCatalogEntry("session", modifiedAt = 1_000L)),
            conversations = mapOf("runtime" to RuntimeConversation(
                messages = listOf(
                    ChatMessage("user", "user", listOf(RemoteContent("text", "prompt")), 2_000L),
                    ChatMessage("tool", "assistant", listOf(RemoteContent("tool_call", toolCallId = "call")),
                        90_000L),
                ),
                turnTimings = mapOf("turn" to TurnTiming("turn", startedAt = 3_000L)),
            )),
        )
        assertEquals(3_000L, state.homeActivityAt(runtime))
        val completed = state.copy(conversations = mapOf("runtime" to
            state.conversations.getValue("runtime").copy(turnTimings =
                mapOf("turn" to TurnTiming("turn", startedAt = 3_000L, durationMs = 1_000L)))))
        assertEquals(4_000L, completed.homeActivityAt(runtime))
    }

    @Test fun recentProjectPickerDeduplicatesFoldersAndUsesActiveSessions() {
        val optics = """C:\\Work\\Optics"""
        val zotero = """C:\\Work\\Zotero"""
        val state = RemoteState(
            sessions = mapOf(
                "a" to SessionCatalogEntry("a", name = "Research", cwd = zotero, modifiedAt = 1_000L),
                "b" to SessionCatalogEntry("b", name = "Reading", cwd = zotero, modifiedAt = 2_000L),
                "c" to SessionCatalogEntry("c", name = "Orbis UI", cwd = optics, modifiedAt = 100L),
                "archived" to SessionCatalogEntry("archived", cwd = "C:/Old", modifiedAt = 9_000L, archived = true),
            ),
            runtimes = mapOf("running" to RuntimeSummary(
                "running", "Codex", optics, "running", sessionId = "c")),
            conversations = mapOf("running" to RuntimeConversation(
                turnTimings = mapOf("recent" to TurnTiming("recent", startedAt = 3_000L)))),
        )
        val projects = state.recentHomeProjects()
        assertEquals(listOf("Optics", "Zotero"), projects.map { it.label })
        assertEquals(1, projects.first().sessionCount)
        assertEquals(2, projects.last().sessionCount)
        assertEquals("Orbis", homeDirectoryLabel("C:/Projects/Orbis/"))
        assertEquals("Zotero", homeDirectoryLabel(zotero))
        val withSecondRuntime = state.copy(runtimes = state.runtimes + ("older" to RuntimeSummary(
            "older", "Codex", zotero, "idle", sessionId = "b")))
        val cards = listOf(
            HomeRuntimeCard(withSecondRuntime.runtimes.getValue("older"), "Reading", false),
            HomeRuntimeCard(withSecondRuntime.runtimes.getValue("running"), "Orbis UI", false),
        )
        assertEquals("running", withSecondRuntime.orderHomeCards(cards).first().runtime.runtimeId)
    }

    @Test fun nativeProjectsTakePrecedenceWithoutHidingKnownFolders() {
        val native = NativeCodexProject("C:/Research/Optics", "Optics PIC", recencyAt = 10_000L)
        val state = RemoteState(
            nativeCodexProjects = listOf(native),
            sessions = mapOf(
                "a" to SessionCatalogEntry("a", cwd = "C:/Research/Optics", modifiedAt = 1_000L),
                "b" to SessionCatalogEntry("b", cwd = "C:/Research/Zotero", modifiedAt = 2_000L),
            ),
        )
        val projects = state.homeProjectPickerEntries()
        assertEquals(2, projects.size)
        assertEquals(listOf("Optics PIC", "Zotero"), projects.map { it.label })
        assertEquals("C:/Research/Optics", projects[0].cwd)
        assertEquals(10_000L, projects[0].lastActivityAt)
    }

    @Test fun projectlessWorkspaceIsTheFirstNewChatLocation() {
        val state = RemoteState(
            projectlessWorkspaceRoot = "C:/Users/test/Documents/Codex",
            sessions = mapOf("old" to SessionCatalogEntry("old", cwd = "C:/work", modifiedAt = 1_000L)),
        )
        val projects = state.homeProjectPickerEntries()
        assertEquals("无项目的聊天", projects.first().label)
        assertEquals("C:/Users/test/Documents/Codex", projects.first().cwd)
        assertEquals(projects.first().cwd, state.defaultDraftDirectory("codex"))
        assertEquals(projects.first().cwd, state.defaultDraftDirectory("codexDesktop"))
        assertEquals("", state.copy(projectlessWorkspaceRoot = null).defaultDraftDirectory("codex"))
        assertEquals("C:/work", state.defaultDraftDirectory("claude"))
    }

    @Test fun nativeCodexRecencyOutranksDiskModifiedAtAndToolOutput() {
        val active = RuntimeSummary("active", "Codex", "C:/Alpha", "running",
            sessionId = "alpha", agentKind = "codex", codexCatalogId = "codex:alpha")
        val older = RuntimeSummary("older", "Codex", "C:/Beta", "idle",
            sessionId = "beta", agentKind = "codex")
        val state = RemoteState(
            sessions = mapOf(
                "codex:alpha" to SessionCatalogEntry("codex:alpha", cwd = "C:/Alpha",
                    modifiedAt = 900_000L, recencyAt = 5_000L),
                "beta" to SessionCatalogEntry("beta", cwd = "C:/Beta",
                    modifiedAt = 100_000L, recencyAt = 8_000L),
            ),
            conversations = mapOf(
                "active" to RuntimeConversation(messages = listOf(
                    ChatMessage("tool-late", "assistant",
                        listOf(RemoteContent("tool_call", toolCallId = "tool")), 1_000_000L)),
            )),
        )
        assertEquals(5_000L, state.homeActivityAt(active))
        assertEquals(8_000L, state.homeActivityAt(older))
        assertEquals("active", state.orderHomeCards(listOf(
            HomeRuntimeCard(active, "Alpha", false),
            HomeRuntimeCard(older, "Beta", false),
        )).first().runtime.runtimeId)
        assertEquals("older", state.orderHomeCards(listOf(
            HomeRuntimeCard(active.copy(status = "idle"), "Alpha", false),
            HomeRuntimeCard(older, "Beta", false),
        )).first().runtime.runtimeId)
        assertEquals("older", state.orderHomeCards(listOf(
            HomeRuntimeCard(active, "Alpha", false),
            HomeRuntimeCard(older, "Beta", true),
        )).first().runtime.runtimeId)
        val nextTurn = state.copy(conversations = state.conversations + ("active" to
            RuntimeConversation(turnTimings = mapOf("new-turn" to
                TurnTiming("new-turn", startedAt = 10_000L)))))
        assertEquals(10_000L, nextTurn.homeActivityAt(active))
    }

}
