package org.refactorkit.java

import org.refactorkit.core.Diagnostic
import org.refactorkit.core.DiagnosticsGate
import org.refactorkit.core.PatchPlan
import org.refactorkit.core.ProjectSnapshot

/** Project transformations that supply their own managed diagnostics instead of ordinary Java diagnostics. */
object JavaProjectApplyDiagnostics {
    private val gates: Map<String, (PatchPlan, (ProjectSnapshot) -> List<Diagnostic>) -> DiagnosticsGate> = mapOf(
        JavaCreateMavenModulePlanner.OPERATION to { plan, _ ->
            DiagnosticsGate.lazyAuthoritative(JavaCreateMavenModulePlanner.DIAGNOSTICS_GATE_ID) {
                JavaCreateMavenModulePlanner().diagnosticsGate(plan)
            }
        },
        JavaRenameMavenModulePlanner.OPERATION to { plan, _ ->
            DiagnosticsGate.lazyAuthoritative(JavaRenameMavenModulePlanner.DIAGNOSTICS_GATE_ID) {
                JavaRenameMavenModulePlanner().diagnosticsGate(plan)
            }
        },
        JavaMoveAcrossMavenModulesPlanner.OPERATION to { _, ownershipDiagnostics ->
            DiagnosticsGate.enabled("java-maven-ownership", ownershipDiagnostics)
        },
    )

    fun ownsOperation(operation: String): Boolean = operation in gates

    fun forPlan(
        plan: PatchPlan,
        ownershipDiagnostics: (ProjectSnapshot) -> List<Diagnostic>,
    ): DiagnosticsGate? = gates[plan.operation]?.invoke(plan, ownershipDiagnostics)
}
