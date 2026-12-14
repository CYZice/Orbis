package com.orbising.orbis

import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentPickersInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun composerMenuShowsAttachmentAndAgentActions() {
        val opened = mutableListOf<String>()
        compose.setContent {
            OrbisTheme {
                ComposerAddMenu(
                    attachmentEnabled = true,
                    conversationKey = "session",
                    onPick = {},
                    onError = { error(it) },
                    onSkills = { opened += "skills" },
                    onCommands = { opened += "commands" },
                )
            }
        }
        val add = compose.onNodeWithContentDescription(L10n.tr("添加附件或技能"))
        add.performClick()
        listOf("拍照", "照片图库", "浏览文件", "/ 命令", "$ 技能").forEach {
            compose.onNodeWithText(L10n.tr(it)).assertIsDisplayed()
        }
        compose.onNodeWithText(L10n.tr("/ 命令")).performClick()
        add.performClick()
        compose.onNodeWithText(L10n.tr("$ 技能")).performClick()
        compose.runOnIdle { assertEquals(listOf("commands", "skills"), opened) }
    }

    @Test fun localDocumentsPickerSeedsPrimaryDocumentsInitialUri() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = LocalDocumentsPicker().createIntent(context, arrayOf("*/*"))
        @Suppress("DEPRECATION")
        val initialUri = intent.getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI)
        assertEquals(localDocumentsInitialUri(), initialUri)
        assertEquals(LOCAL_DOCUMENTS_AUTHORITY, initialUri?.authority)
        assertEquals(LOCAL_DOCUMENTS_DOCUMENT_ID, DocumentsContract.getDocumentId(initialUri))
    }
}
