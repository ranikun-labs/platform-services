package com.ranikunlabs.platform.sharedai.application

import com.ranikunlabs.platform.sharedai.core.ExecutionContext
import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class SyntheticFinanceJournalProductToolTest {
    @Test fun `source is resolved for only current request and selected journal`() {
        val snapshot = SyntheticJournalSnapshot("snapshot:synthetic", "request-a", "journal:synthetic-a", 7, setOf("title"))
        val tool = SyntheticFinanceJournalProductTool { if (it == snapshot.reference) snapshot else null }
        fun context(refs: Set<String>, request: String = "request-a") = ExecutionContext(ExecutionScope("finance", "tenant:synthetic", refs), "synthetic-owner", request, "execution:synthetic", "correlation:synthetic")
        val allowed = setOf(snapshot.reference, snapshot.journalReference)
        assertThat(tool.readFact(context(allowed)).sourceReference).isEqualTo(snapshot.reference)
        assertThatThrownBy { tool.readFact(context(allowed, "request-b")) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { tool.readFact(context(setOf(snapshot.reference, "journal:other"))) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { tool.readFact(context(setOf("snapshot:unknown", snapshot.journalReference))) }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
