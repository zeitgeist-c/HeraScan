package com.seninadin.herascan

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seninadin.herascan.db.HeraScanDatabase
import com.seninadin.herascan.pdf.PdfEngine
import com.seninadin.herascan.utils.deletePrivateCopies
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DocumentFeatureFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun opensExternalPdfSavesItReadsExistingTextAndFindsItsSecondPage() {
        val context = compose.activity.applicationContext
        val files = File(context.cacheDir, "pdfs").apply { mkdirs() }
        val fixture = File.createTempFile("import-test-", ".pdf", files)
        val title = fixture.nameWithoutExtension
        try {
            PdfEngine(context)
            PDDocument().use { document ->
                listOf("HeraScan test cover", "Reference INV-9011-52").forEach { line ->
                    val page = PDPage()
                    document.addPage(page)
                    PDPageContentStream(document, page).use { stream ->
                        stream.beginText()
                        stream.setFont(PDType1Font.HELVETICA, 24f)
                        stream.newLineAtOffset(65f, 650f)
                        stream.showText(line)
                        stream.endText()
                    }
                }
                document.save(fixture)
            }
            compose.waitForIdle()
            val continueText = compose.activity.getString(R.string.continue_button)
            if (compose.onAllNodesWithText(continueText).fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithText(continueText).performClick()
            }
            val content = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", fixture)
            compose.runOnUiThread {
                context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setClass(context, MainActivity::class.java)
                    setDataAndType(content, "application/pdf")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }
            awaitText(compose.activity.getString(R.string.rename_document))
            compose.onNodeWithText(compose.activity.getString(R.string.save)).performClick()
            val read = compose.activity.getString(R.string.read_all_pages, 2)
            awaitText(read)
            val dao = HeraScanDatabase.getDatabase(context).scanHistoryDao()
            compose.waitUntil(15_000) { runBlocking { dao.getStorageReferences().any { it.title == title } } }
            fixture.delete()
            compose.onNodeWithText(read).performClick()
            awaitText("Reference INV-9011-52", substring = true)
            androidx.test.espresso.Espresso.pressBack()
            val search = compose.activity.getString(R.string.document_search)
            awaitText(search)
            compose.onNode(hasText(search)).performTextInput("INV-9011-52")
            val second = compose.activity.getString(R.string.page_number, 2)
            awaitText(second)
            compose.onNodeWithText(title).performClick()
            awaitText(compose.activity.getString(R.string.pdf_viewer))
            val indicator = compose.activity.getString(R.string.page_x_of_y, 2, 2)
            awaitText(indicator)
            compose.onNodeWithText(indicator).assertIsDisplayed()
        } finally {
            fixture.delete()
            runBlocking {
                val dao = HeraScanDatabase.getDatabase(context).scanHistoryDao()
                dao.getStorageReferences().filter { it.title == title }.forEach { record ->
                    dao.deleteScan(record)
                    deletePrivateCopies(context, record.pdfUri, record.thumbnailUri)
                }
            }
        }
    }

    private fun awaitText(text: String, substring: Boolean = false) {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
