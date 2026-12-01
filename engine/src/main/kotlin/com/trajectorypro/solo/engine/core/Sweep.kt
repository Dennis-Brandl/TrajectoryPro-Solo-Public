package com.trajectorypro.solo.engine.core

import com.trajectorypro.solo.engine.store.StoreTx

// Port of MissionEngine/src/core/sweep.ts `runSweep` (C.8.4) for standalone Solo's ONE device-wide
// "work center": `workflow_instance` rows in a final status whose completed_at is older than the
// retention window are disposable; `runtime_history` is the permanent record. An instance that
// still OWNS an environment hold (a holder row in the registry) is never swept (2026-11-10 rule:
// holds outlive the run, and dropping the owner would leave in_use elevated with no holder).
// The reference's FK cascades drop step_instance, trace_entry and wc_resource_waiter rows; in Solo
// the registry is one document, so the waiters are removed from it in the same transaction.
// MissionEngine.sweepFinished drives the batches and the per-instance locks (SKIP LOCKED).

private fun holderOwners(tx: StoreTx): Set<String> = tx.envResources().holders.mapTo(HashSet()) { it.instanceId }

/**
 * Up to [batchSize] sweepable instance ids, oldest `endedAt` first: final status, `endedAt < cutoff`,
 * owning no holder row. Over-fetches by the number of holder owners so skipped owners never shrink
 * the batch (the reference filters them inside the LIMITed subquery).
 */
internal fun sweepCandidates(tx: StoreTx, cutoff: Long, batchSize: Int): List<String> {
    val owners = holderOwners(tx)
    return tx.finishedInstances(InstanceStatus.TERMINAL, cutoff, batchSize + owners.size)
        .filter { it.id !in owners }.take(batchSize).map { it.id }
}

/**
 * Re-check [ids] under the transaction and delete every one still sweepable (with its steps and
 * trace), then drop the deleted instances' registry waiters. Returns the number deleted.
 */
internal fun deleteSwept(tx: StoreTx, ids: Collection<String>, cutoff: Long): Int {
    val owners = holderOwners(tx)
    val gone = ids.filterTo(LinkedHashSet()) { id ->
        val row = tx.instance(id)
        row != null && row.status in InstanceStatus.TERMINAL && row.endedAt != null && row.endedAt < cutoff && id !in owners
    }
    if (gone.isEmpty()) return 0
    gone.forEach(tx::deleteInstance)
    val reg = tx.envResources()
    if (reg.waiters.any { it.instanceId in gone }) tx.saveEnvResources(reg.copy(waiters = reg.waiters.filter { it.instanceId !in gone }))
    return gone.size
}
