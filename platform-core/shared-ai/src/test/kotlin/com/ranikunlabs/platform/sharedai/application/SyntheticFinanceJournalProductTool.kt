package com.ranikunlabs.platform.sharedai.application

import com.ranikunlabs.platform.sharedai.core.ExecutionContext
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.ranikunlabs.platform.sharedai.ports.ProductToolPort

/** Test-only, same-process resolver; it is not a production authorization or transport contract. */
data class SyntheticJournalSnapshot(
    val reference: String,
    val requestReference: String,
    val journalReference: String,
    val revision: Long,
    val fields: Set<String>,
)

class SyntheticFinanceJournalProductTool(
    private val resolve: (String) -> SyntheticJournalSnapshot?,
) : ProductToolPort {
    override fun readFact(context: ExecutionContext): ProductFact {
        require(context.scope.productReference == "finance")
        val reference = context.scope.resourceReferences.single { it.startsWith("snapshot:") }
        val snapshot = requireNotNull(resolve(reference))
        require(snapshot.reference == reference && snapshot.requestReference == context.requestReference)
        require(snapshot.revision >= 0 && snapshot.fields.isNotEmpty())
        require(context.scope.resourceReferences == setOf(snapshot.journalReference, reference))
        return ProductFact(context.executionReference, context.scope, reference, "fixture:synthetic-journal-tool", "journal-snapshot", "synthetic")
    }
}
