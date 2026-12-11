package app.skerry.ui.connection

import app.skerry.shared.ssh.AgentDecision
import app.skerry.ui.design.PromptQueue

/** A local authorization question bound to the exact host and key being used. */
data class AgentSignatureQuestion(val id: Long, val host: String, val key: String)

class AgentSignaturePromptController {
    private val queue = PromptQueue<AgentSignatureQuestion, AgentDecision>(120_000, { it.id })
    val pending = queue.pending

    suspend fun confirm(host: String, key: String): AgentDecision =
        queue.ask({ AgentSignatureQuestion(it, host, key) }, AgentDecision.Deny)

    fun answer(id: Long, decision: AgentDecision) = queue.answer(id, decision)
    fun cancelPending() = queue.cancelPending(AgentDecision.Deny)
}
