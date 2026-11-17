package com.example.engine.retouch.core

import com.example.engine.retouch.state.RetouchFaceState

/**
 * One retouch processing module. Each category registers exactly one processor with the
 * [RetouchEngineRegistry]; the registry owns the dependency graph and evaluation order so
 * modules never call each other directly (no circular dependencies by construction).
 *
 * Processors are PURE: they turn (state, geometry) into a render plan. GPU execution lives in
 * the RetouchStage / RetouchRenderEngine, which consumes the plan for preview AND export.
 */
interface RetouchProcessor {
  val category: RetouchCategory

  /** Categories that must be evaluated before this one (acyclic by contract, verified in tests). */
  val dependencies: List<RetouchCategory>

  /** True when [state] contains values this processor must render. */
  fun isActive(state: RetouchFaceState): Boolean
}

/**
 * Registry of the retouch processing modules with a topologically-sorted evaluation order.
 * A user-reordered order ([RetouchState.order]) is honoured as long as it stays consistent
 * with the dependency graph; cycles are rejected up front.
 */
class RetouchEngineRegistry {

  private val processors = LinkedHashMap<RetouchCategory, RetouchProcessor>()
  private var cachedOrder: List<RetouchCategory>? = null

  fun register(processor: RetouchProcessor) {
    require(!processors.containsKey(processor.category)) {
      "Duplicate retouch processor for ${processor.category}"
    }
    processors[processor.category] = processor
    cachedOrder = null
  }

  fun processorFor(category: RetouchCategory): RetouchProcessor? = processors[category]

  fun all(): List<RetouchProcessor> = processors.values.toList()

  /**
   * Resolves the evaluation order for [preferredOrder] (category ids from the state).
   * Unknown ids are ignored; a preferred order that violates dependencies is corrected by
   * falling back to a topological sort of the registered graph.
   */
  fun evaluationOrder(preferredOrder: List<String> = emptyList()): List<RetouchCategory> {
    cachedOrder?.takeIf { preferredOrder.isEmpty() }?.let { return it }
    val preferred = preferredOrder.mapNotNull { RetouchCategory.fromId(it) }
      .filter { processors.containsKey(it) }
    val order = if (preferred.isNotEmpty() && respectsDependencies(preferred)) preferred
    else topologicalOrder()
    if (preferredOrder.isEmpty()) cachedOrder = order
    return order
  }

  private fun respectsDependencies(order: List<RetouchCategory>): Boolean {
    val seen = HashSet<RetouchCategory>()
    for (cat in order) {
      val p = processors[cat] ?: continue
      if (!p.dependencies.all { it in seen || !processors.containsKey(it) }) return false
      seen.add(cat)
    }
    return processors.keys.all { it in seen }
  }

  /** Kahn topological sort over the registered dependency edges; deterministic (insertion-ordered). */
  fun topologicalOrder(): List<RetouchCategory> {
    val indegree = HashMap<RetouchCategory, Int>()
    val dependents = HashMap<RetouchCategory, MutableList<RetouchCategory>>()
    processors.values.forEach { p ->
      indegree.putIfAbsent(p.category, 0)
      p.dependencies.filter { processors.containsKey(it) }.forEach { dep ->
        indegree[p.category] = (indegree[p.category] ?: 0) + 1
        dependents.getOrPut(dep) { mutableListOf() }.add(p.category)
      }
    }
    val ready = ArrayDeque<RetouchCategory>()
    processors.keys.forEach { cat -> if ((indegree[cat] ?: 0) == 0) ready.add(cat) }
    val out = ArrayList<RetouchCategory>(processors.size)
    while (ready.isNotEmpty()) {
      val cat = ready.removeFirst()
      out.add(cat)
      dependents[cat]?.forEach { next ->
        val left = (indegree[next] ?: 1) - 1
        indegree[next] = left
        if (left == 0) ready.add(next)
      }
    }
    require(out.size == processors.size) { "Circular dependency in retouch engine graph" }
    return out
  }
}
