package org.refactorkit.enterprise

import org.refactorkit.core.PatchStatus
import org.refactorkit.core.ProjectSnapshot
import org.refactorkit.core.SourceFile
import org.refactorkit.core.SourcePosition
import org.refactorkit.core.Workspace
import org.refactorkit.core.WorkspaceEditSimulator
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EnterpriseSemanticAndRefactoringTest {

    @Test
    fun discoversSpringAndJakartaBeansEndpointsInspectionsAndConfigNavigation() {
        val tempRoot = Files.createTempDirectory("rfk-enterprise-test")
        try {
            val propsJavaPath = Path.of("src/main/java/com/acme/PaymentProperties.java")
            val gatewayPath = Path.of("src/main/java/com/acme/PaymentGateway.java")
            val stripePath = Path.of("src/main/java/com/acme/StripeGateway.java")
            val paypalPath = Path.of("src/main/java/com/acme/PaypalGateway.java")
            val controllerPath = Path.of("src/main/java/com/acme/OrderController.java")
            val kotlinJaxRsPath = Path.of("src/main/kotlin/com/acme/ItemResource.kt")
            val appYmlPath = Path.of("src/main/resources/application.yml")
            val appPropsPath = Path.of("src/main/resources/application-dev.properties")

            val propsJava = """
                package com.acme;
                import org.springframework.boot.context.properties.ConfigurationProperties;

                @ConfigurationProperties(prefix = "app.payment")
                public class PaymentProperties {
                    private int retryCount;
                    private int timeout;
                }
            """.trimIndent()

            val gatewayJava = """
                package com.acme;
                public interface PaymentGateway {}
            """.trimIndent()

            val stripeJava = """
                package com.acme;
                import org.springframework.stereotype.Service;

                @Service("stripeGateway")
                public class StripeGateway implements PaymentGateway {}
            """.trimIndent()

            val paypalJava = """
                package com.acme;
                import org.springframework.stereotype.Service;

                @Service("paypalGateway")
                public class PaypalGateway implements PaymentGateway {}
            """.trimIndent()

            val controllerJava = """
                package com.acme;
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.web.bind.annotation.*;

                @RestController
                @RequestMapping("/api/v1/orders")
                public class OrderController {
                    private final PaymentGateway gateway;

                    @Value("${'$'}{app.payment.timeout:5000}")
                    private int timeoutMs;

                    public OrderController(PaymentGateway gateway) {
                        this.gateway = gateway;
                    }

                    @GetMapping("/{id}")
                    public String getOrder(@PathVariable("id") String orderId, @RequestParam(value = "verbose", required = false) boolean verbose) {
                        return orderId;
                    }

                    @PostMapping
                    public String createOrder(@RequestBody String payload) {
                        return payload;
                    }
                }
            """.trimIndent()

            val itemResourceKt = """
                package com.acme
                import jakarta.ws.rs.*

                @Path("/jaxrs/items")
                class ItemResource {
                    @DELETE
                    @Path("/{itemId}")
                    fun deleteItem(@PathParam("itemId") itemId: String) {}
                }
            """.trimIndent()

            val appYml = """
                server:
                  port: 9090
                app:
                  payment:
                    retry-count: three
                    timeout: 3000
                ---
                spring:
                  config:
                    activate:
                      on-profile: prod
                app:
                  payment:
                    timeout: 1500
            """.trimIndent()

            val appDevProps = """
                app.payment.timeout=4500
                app.payment.derived=${'$'}{app.payment.timeout}
            """.trimIndent()

            val client = EnterpriseWorkspaceClient(tempRoot)
            client.syncDocument(propsJavaPath, propsJava)
            client.syncDocument(gatewayPath, gatewayJava)
            client.syncDocument(stripePath, stripeJava)
            client.syncDocument(paypalPath, paypalJava)
            client.syncDocument(controllerPath, controllerJava)
            client.syncDocument(kotlinJaxRsPath, itemResourceKt)
            client.syncDocument(appYmlPath, appYml)
            client.syncDocument(appPropsPath, appDevProps)

            val model = client.inspectModel()
            assertTrue("spring-boot" in model.frameworks)
            assertTrue("jakarta-ee" in model.frameworks)
            assertEquals(9090, model.serverPort)

            // Endpoints discovered across Java Spring Web & Kotlin Jakarta JAX-RS
            assertEquals(3, model.endpoints.size)
            val getOrder = model.endpoints.first { it.httpMethod == "GET" && it.fullPath == "/api/v1/orders/{id}" }
            assertEquals(2, getOrder.parameters.size)
            assertTrue(model.endpoints.any { it.httpMethod == "POST" && it.fullPath == "/api/v1/orders" && it.hasRequestBody })
            assertTrue(model.endpoints.any { it.httpMethod == "DELETE" && it.fullPath == "/jaxrs/items/{itemId}" })

            // Ambiguous bean inspection (StripeGateway vs PaypalGateway without @Qualifier/@Primary)
            assertTrue(model.inspections.any { it.code == "enterprise.ambiguous-bean" })
            // Type mismatch inspection (`retry-count: three` bound to `int retryCount`)
            assertTrue(model.inspections.any { it.code == "config.type-mismatch" && it.message.contains("app.payment.retry-count") })

            // F12 Definition from application.yml `retry-count: three` (line 4) -> PaymentProperties.java `retryCount`
            val defs = client.definition(appYmlPath, SourcePosition(4, 6))
            assertEquals(listOf(propsJavaPath), defs.map { it.path })

            // Multi-profile hover on `timeout` in application.yml (shows default, prod, and dev values + PaymentProperties)
            val hover = client.hover(appYmlPath, SourcePosition(5, 6))
            assertNotNull(hover)
            assertTrue(hover.markdown.contains("PaymentProperties"))
            assertTrue(hover.markdown.contains("[prod]"))
            assertTrue(hover.markdown.contains("[dev]"))

            // Cross-language WAL rename `app.payment.timeout` -> `app.payment.read-timeout`
            val snapshot = ProjectSnapshot(
                workspace = Workspace(tempRoot),
                modules = emptyList(),
                files = listOf(
                    SourceFile(propsJavaPath, propsJava, "java"),
                    SourceFile(controllerPath, controllerJava, "java"),
                    SourceFile(appYmlPath, appYml, "yaml"),
                    SourceFile(appPropsPath, appDevProps, "properties"),
                ),
            )
            val renamePlan = EnterpriseManagedRefactoringService.previewRenameConfigProperty(
                snapshot = snapshot,
                client = client,
                relativePath = appYmlPath,
                position = SourcePosition(5, 6),
                explicitOldKey = null,
                rawNewName = "app.payment.read-timeout",
            )
            assertEquals(PatchStatus.PREVIEW, renamePlan.status)
            assertEquals(setOf(controllerPath, appYmlPath, appPropsPath), renamePlan.affectedFiles)

            val postRename = WorkspaceEditSimulator.apply(snapshot, renamePlan.workspaceEdit)
            val gate = EnterpriseManagedRefactoringService.diagnosticsGate(tempRoot)
            assertTrue(gate.provider!!.invoke(postRename).isEmpty())

            val updatedYml = postRename.trackedFiles.first { it.path == appYmlPath }.content
            val updatedProps = postRename.trackedFiles.first { it.path == appPropsPath }.content
            val updatedController = postRename.trackedFiles.first { it.path == controllerPath }.content
            assertTrue(updatedYml.contains("    read-timeout: 3000"))
            assertTrue(updatedYml.contains("    read-timeout: 1500"))
            assertTrue(updatedProps.contains("app.payment.read-timeout=4500"))
            assertTrue(updatedProps.contains("${'$'}{app.payment.read-timeout}"))
            assertTrue(updatedController.contains("@Value(\"${'$'}{app.payment.read-timeout:5000}\")"))
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }
}
