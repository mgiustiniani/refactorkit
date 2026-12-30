package org.refactorkit.web

import org.refactorkit.core.FileEdit
import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.SourceRange
import org.refactorkit.core.Workspace
import org.refactorkit.core.WorkspaceEditSimulator
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WebSemanticAndRefactoringTest {

    @Test
    fun resolvesCrossFileHtmlCssCssModulesAndTsxNavigationAssistAndDiagnostics() {
        val tempRoot = Files.createTempDirectory("rfk-web-test")
        try {
            val tokensPath = Path.of("styles/tokens.css")
            val appCssPath = Path.of("styles/app.css")
            val moduleCssPath = Path.of("components/Button.module.css")
            val htmlPath = Path.of("index.html")
            val tsxPath = Path.of("components/Button.tsx")

            val tokensCss = """
                :root {
                  --brand-primary: #2563eb;
                  --surface-card: var(--brand-primary);
                }
            """.trimIndent()

            val appCss = """
                @import "./tokens.css";

                #hero-banner {
                  background: var(--surface-card);
                }

                .btn-primary {
                  color: var(--brand-primary);
                  background: var(--missing-token);
                }
            """.trimIndent()

            val moduleCss = """
                .primaryAction {
                  padding: 8px 16px;
                }
                .btn-icon {
                  width: 16px;
                }
            """.trimIndent()

            val indexHtml = """
                <!DOCTYPE html>
                <html>
                  <head>
                    <link rel="stylesheet" href="./styles/app.css">
                  </head>
                  <body>
                    <section id="hero-banner" class="card btn-primary">
                      <a href="#hero-banner">Top</a>
                      <img src="./missing.png">
                    </section>
                  </body>
                </html>
            """.trimIndent()

            val buttonTsx = """
                import styles from "./Button.module.css";
                import "../styles/app.css";

                export function Button() {
                  return (
                    <button className="btn-primary" id="cta-btn">
                      <span className={styles.primaryAction}>Go</span>
                      <i className={styles["btn-icon"]} />
                    </button>
                  );
                }
            """.trimIndent()

            val client = WebWorkspaceSemanticClient(tempRoot)
            client.syncDocument(tokensPath, tokensCss)
            client.syncDocument(appCssPath, appCss)
            client.syncDocument(moduleCssPath, moduleCss)
            client.syncDocument(htmlPath, indexHtml)
            client.syncDocument(tsxPath, buttonTsx)

            // 1. Diagnostics: unresolved custom property in app.css + missing alt & asset in index.html
            val diags = client.diagnostics()
            assertTrue(diags.any { it.code == "css.unresolved-custom-property" && it.message.contains("--missing-token") })
            assertTrue(diags.any { it.code == "html.img-missing-alt" })
            assertTrue(diags.any { it.code == "html.unresolved-asset" && it.message.contains("missing.png") })

            // 2. Document symbols & workspace symbols
            val htmlSymbols = client.documentSymbols(htmlPath)
            assertEquals(1, htmlSymbols.size)
            assertEquals("html", htmlSymbols.first().name)
            val wsSymbols = client.workspaceSymbols("brand-primary")
            assertTrue(wsSymbols.any { it.name == "--brand-primary" && it.location.path == tokensPath })

            // 3. F12 Definition from HTML class="card btn-primary" -> styles/app.css .btn-primary
            val htmlBtnDefs = client.definition(htmlPath, SourcePosition(6, 45))
            assertEquals(listOf(appCssPath), htmlBtnDefs.map { it.path })
            assertEquals(6, htmlBtnDefs.single().range.start.line)

            // 4. F12 Definition from HTML <link href="./styles/app.css"> -> styles/app.css
            val linkDefs = client.definition(htmlPath, SourcePosition(3, 38))
            assertEquals(listOf(appCssPath), linkDefs.map { it.path })

            // 5. F12 Definition from CSS #hero-banner -> index.html id="hero-banner"
            val idDefs = client.definition(appCssPath, SourcePosition(2, 4))
            assertEquals(listOf(htmlPath), idDefs.map { it.path })

            // 6. F12 Definition from TSX className="btn-primary" -> styles/app.css .btn-primary
            val tsxClassDefs = client.definition(tsxPath, SourcePosition(5, 27))
            assertEquals(listOf(appCssPath), tsxClassDefs.map { it.path })

            // 7. F12 Definition from TSX styles.primaryAction -> components/Button.module.css .primaryAction
            val tsxModDefs = client.definition(tsxPath, SourcePosition(6, 34))
            assertEquals(listOf(moduleCssPath), tsxModDefs.map { it.path })
            assertEquals(0, tsxModDefs.single().range.start.line)

            // 8. Cross-file References on .btn-primary (app.css + index.html + Button.tsx)
            val classRefs = client.references(appCssPath, SourcePosition(6, 4), includeDeclaration = true)
            assertEquals(setOf(appCssPath, htmlPath, tsxPath), classRefs.map { it.path }.toSet())

            // 9. Call Hierarchy on --brand-primary (incoming: --surface-card and color)
            val hierarchy = client.callHierarchy(tokensPath, SourcePosition(1, 6), "both")
            assertNotNull(hierarchy.target)
            assertEquals("--brand-primary", hierarchy.target?.name)
            assertEquals(2, hierarchy.incoming.size)

            // 10. Hover & Completion & Signature Help & Code Actions
            val hover = client.hover(appCssPath, SourcePosition(7, 16))
            assertNotNull(hover)
            assertTrue(hover.markdown.contains("--brand-primary") && hover.markdown.contains("#2563eb"))

            val tsxModuleCompletions = client.completion(
                tsxPath,
                SourcePosition(6, 30), // right after `styles.`
                ".",
            )
            assertTrue(tsxModuleCompletions.items.any { it.label == "primaryAction" })
            assertTrue(tsxModuleCompletions.items.any { it.label == "btnIcon" })

            val actions = client.codeActions(
                htmlPath,
                SourceRange(SourcePosition(8, 8), SourcePosition(8, 30)),
                emptyList(),
            )
            assertTrue(actions.any { it.title.contains("alt=\"\"") })
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun previewsCrossFileWalRenameFormatOrganizeAndExtractUnderDiagnosticsGate() {
        val tempRoot = Files.createTempDirectory("rfk-web-refactor")
        try {
            val cssPath = Path.of("styles/app.css")
            val modPath = Path.of("ui/Card.module.css")
            val htmlPath = Path.of("index.html")
            val tsxPath = Path.of("ui/Card.tsx")

            val cssSource = SourceFile(
                path = cssPath,
                languageId = "css",
                content = "@import \"./z.css\";\n@import \"./a.css\";\n\n.cta-btn {\n  color: #1d4ed8;\n}\n",
            )
            val modSource = SourceFile(
                path = modPath,
                languageId = "css",
                content = ".cardHeader {\n  font-weight: 600;\n}\n",
            )
            val htmlSource = SourceFile(
                path = htmlPath,
                languageId = "html",
                content = "<!DOCTYPE html>\n<html><head></head><body><button class=\"cta-btn\" style=\"padding: 8px\">Click</button></body></html>\n",
            )
            val tsxSource = SourceFile(
                path = tsxPath,
                languageId = "typescript",
                content = "import styles from \"./Card.module.css\";\nexport const Card = () => <div className=\"cta-btn\"><h2 className={styles.cardHeader}>Title</h2></div>;\n",
            )

            val snapshot = ProjectSnapshot(
                workspace = Workspace(tempRoot),
                modules = emptyList(),
                files = listOf(cssSource, modSource, htmlSource, tsxSource),
            )
            val client = WebWorkspaceSemanticClient(tempRoot)
            for (sf in snapshot.trackedFiles) client.syncDocument(sf.path, sf.content)

            // 1. Cross-file Rename `.cta-btn` -> `primary-cta` across app.css, index.html, and Card.tsx
            val classRenamePlan = WebManagedRefactoringService.previewRename(
                snapshot = snapshot,
                client = client,
                relativePath = cssPath,
                position = SourcePosition(3, 3),
                rawNewName = "primary-cta",
            )
            assertEquals(PatchStatus.PREVIEW, classRenamePlan.status)
            assertEquals(setOf(cssPath, htmlPath, tsxPath), classRenamePlan.affectedFiles)
            val postClassRename = WorkspaceEditSimulator.apply(snapshot, classRenamePlan.workspaceEdit)
            val gate = WebManagedRefactoringService.diagnosticsGate(tempRoot)
            assertTrue(gate.provider!!.invoke(postClassRename).isEmpty())
            assertTrue(postClassRename.trackedFiles.first { it.path == cssPath }.content.contains(".primary-cta"))
            assertTrue(postClassRename.trackedFiles.first { it.path == htmlPath }.content.contains("class=\"primary-cta\""))
            assertTrue(postClassRename.trackedFiles.first { it.path == tsxPath }.content.contains("className=\"primary-cta\""))

            // 2. CSS Module Rename `.cardHeader` -> `card-header` (upgrades `styles.cardHeader` -> `styles["card-header"]`)
            val modRenamePlan = WebManagedRefactoringService.previewRename(
                snapshot = snapshot,
                client = client,
                relativePath = modPath,
                position = SourcePosition(0, 4),
                rawNewName = "card-header",
            )
            assertEquals(PatchStatus.PREVIEW, modRenamePlan.status)
            val postModRename = WorkspaceEditSimulator.apply(snapshot, modRenamePlan.workspaceEdit)
            assertTrue(postModRename.trackedFiles.first { it.path == modPath }.content.contains(".card-header"))
            assertTrue(postModRename.trackedFiles.first { it.path == tsxPath }.content.contains("styles[\"card-header\"]"))

            // 3. Organize CSS @import directives
            val orgPlan = WebManagedRefactoringService.previewOrganizeImports(snapshot, cssSource)
            assertEquals(PatchStatus.PREVIEW, orgPlan.status)
            val postOrg = WorkspaceEditSimulator.apply(snapshot, orgPlan.workspaceEdit)
            val orgCss = postOrg.trackedFiles.first { it.path == cssPath }.content
            assertTrue(orgCss.indexOf("./a.css") < orgCss.indexOf("./z.css"))

            // 4. Extract CSS value `#1d4ed8` -> `:root { --brand-blue: #1d4ed8; }` + `var(--brand-blue)`
            val extractCssPlan = WebManagedRefactoringService.previewExtract(
                snapshot = snapshot,
                source = cssSource,
                range = SourceRange(SourcePosition(4, 9), SourcePosition(4, 16)),
                requestedName = "--brand-blue",
            )
            assertEquals(PatchStatus.PREVIEW, extractCssPlan.status)
            val postExtractCss = WorkspaceEditSimulator.apply(snapshot, extractCssPlan.workspaceEdit)
            val extractedCssText = postExtractCss.trackedFiles.first { it.path == cssPath }.content
            assertTrue(extractedCssText.contains("--brand-blue: #1d4ed8;"))
            assertTrue(extractedCssText.contains("color: var(--brand-blue);"))
            assertTrue(gate.provider!!.invoke(postExtractCss).isEmpty())

            // 5. Extract HTML inline `style="padding: 8px"` -> `<style>` rule + `class="cta-btn padded-btn"`
            val extractHtmlPlan = WebManagedRefactoringService.previewExtract(
                snapshot = snapshot,
                source = htmlSource,
                range = SourceRange(SourcePosition(1, 45), SourcePosition(1, 65)),
                requestedName = "padded-btn",
            )
            assertEquals(PatchStatus.PREVIEW, extractHtmlPlan.status)
            val postExtractHtml = WorkspaceEditSimulator.apply(snapshot, extractHtmlPlan.workspaceEdit)
            val extractedHtmlText = postExtractHtml.trackedFiles.first { it.path == htmlPath }.content
            assertTrue(extractedHtmlText.contains(".padded-btn { padding: 8px; }"))
            assertTrue(extractedHtmlText.contains("class=\"cta-btn padded-btn\""))
            assertFalse(extractedHtmlText.contains("style=\"padding: 8px\""))
            assertTrue(gate.provider!!.invoke(postExtractHtml).isEmpty())

            // 6. Format HTML
            val formatHtmlPlan = WebManagedRefactoringService.previewFormat(snapshot, htmlSource)
            assertEquals(PatchStatus.PREVIEW, formatHtmlPlan.status)
            val postFormatHtml = WorkspaceEditSimulator.apply(snapshot, formatHtmlPlan.workspaceEdit)
            assertTrue(gate.provider!!.invoke(postFormatHtml).isEmpty())
            assertTrue((formatHtmlPlan.workspaceEdit.edits.single() as FileEdit.Modify).textEdits.isNotEmpty())
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }
}
