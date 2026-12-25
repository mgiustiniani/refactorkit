package org.refactorkit.core

/**
 * Inspects the module edges recorded by one provider in a captured project snapshot.
 * Each reported group is a strongly connected component with a cycle, including self-dependencies.
 */
object ProjectDependencyCycleInspection {
    // Bound the encoded result even when every module ID needs JSON escaping.
    private const val MAX_MODULE_ID_CHARS = 128

    fun inspect(
        snapshot: ProjectSnapshot,
        expectedSnapshotHash: String,
        providerId: String,
    ): ProjectDependencyCycleResult {
        fun refuse(reason: ProjectDependencyCycleRefusal, status: BuildModelStatus? = null) =
            ProjectDependencyCycleResult.Refused(snapshot.hash, providerId, reason, status)

        if (snapshot.hash != expectedSnapshotHash) return refuse(ProjectDependencyCycleRefusal.SNAPSHOT_STALE)
        val model = snapshot.buildModels.firstOrNull { it.providerId == providerId }
            ?: return refuse(ProjectDependencyCycleRefusal.BUILD_MODEL_NOT_FOUND)
        when (model.status) {
            BuildModelStatus.AVAILABLE -> Unit
            BuildModelStatus.PARTIAL -> return refuse(ProjectDependencyCycleRefusal.BUILD_MODEL_PARTIAL, model.status)
            else -> return refuse(ProjectDependencyCycleRefusal.BUILD_MODEL_UNAVAILABLE, model.status)
        }
        if (model.modules.size > ProtocolLimits.MAX_BUILD_MODULES || model.modules.any { it.id.length > MAX_MODULE_ID_CHARS }) {
            return refuse(ProjectDependencyCycleRefusal.GRAPH_LIMIT_EXCEEDED, model.status)
        }
        return ProjectDependencyCycleResult.Ready(snapshot.hash, model.providerId, cyclicGroups(model.modules))
    }

    private fun cyclicGroups(modules: List<BuildModule>): List<List<String>> {
        val ids = modules.map(BuildModule::id).sorted()
        val indexes = ids.withIndex().associate { it.value to it.index }
        val byId = modules.associateBy(BuildModule::id)
        val dependencies = ids.map { id ->
            byId.getValue(id).sourceSets.asSequence()
                .filter { it.kind == SourceSetKind.MAIN }
                .flatMap { it.moduleDependencies.asSequence() }
                .filter { it.scope == DependencyScope.COMPILE || it.scope == DependencyScope.PROVIDED }
                .map { indexes.getValue(it.targetModuleId) }
                .distinct()
                .toList()
        }
        val dependents = List(ids.size) { mutableListOf<Int>() }
        dependencies.forEachIndexed { module, targets ->
            targets.forEach { target -> dependents[target].add(module) }
        }

        // A reverse walk in descending finish order isolates one strongly connected component at a time.
        val seen = BooleanArray(ids.size)
        val pending = ArrayDeque<Int>()
        val groups = mutableListOf<List<String>>()
        for (root in finishOrder(dependencies).asReversed()) {
            if (seen[root]) continue
            seen[root] = true
            pending.addLast(root)
            val group = mutableListOf<Int>()
            while (pending.isNotEmpty()) {
                val module = pending.removeLast()
                group.add(module)
                for (dependent in dependents[module]) {
                    if (seen[dependent]) continue
                    seen[dependent] = true
                    pending.addLast(dependent)
                }
            }
            if (group.size > 1 || root in dependencies[root]) {
                groups.add(group.sorted().map(ids::get))
            }
        }
        return groups.sortedBy { it.first() }
    }

    private data class Visit(val module: Int, val targets: Iterator<Int>)

    private fun finishOrder(dependencies: List<List<Int>>): List<Int> {
        val seen = BooleanArray(dependencies.size)
        val finished = ArrayList<Int>(dependencies.size)
        val pending = ArrayDeque<Visit>()
        for (root in dependencies.indices) {
            if (seen[root]) continue
            seen[root] = true
            pending.addLast(Visit(root, dependencies[root].iterator()))
            while (pending.isNotEmpty()) {
                val visit = pending.last()
                if (!visit.targets.hasNext()) {
                    finished.add(pending.removeLast().module)
                    continue
                }
                val next = visit.targets.next()
                if (seen[next]) continue
                seen[next] = true
                pending.addLast(Visit(next, dependencies[next].iterator()))
            }
        }
        return finished
    }
}

sealed interface ProjectDependencyCycleResult {
    val snapshotHash: String
    val providerId: String

    data class Ready(
        override val snapshotHash: String,
        override val providerId: String,
        val cyclicModuleGroups: List<List<String>>,
    ) : ProjectDependencyCycleResult

    data class Refused(
        override val snapshotHash: String,
        override val providerId: String,
        val reason: ProjectDependencyCycleRefusal,
        val buildModelStatus: BuildModelStatus?,
    ) : ProjectDependencyCycleResult
}

enum class ProjectDependencyCycleRefusal(val code: String) {
    SNAPSHOT_STALE("architecture.snapshotStale"),
    BUILD_MODEL_NOT_FOUND("architecture.buildModelNotFound"),
    BUILD_MODEL_PARTIAL("architecture.buildModelPartial"),
    BUILD_MODEL_UNAVAILABLE("architecture.buildModelUnavailable"),
    GRAPH_LIMIT_EXCEEDED("architecture.graphLimitExceeded"),
}
