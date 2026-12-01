package world.ai.ai_world_flutter

/** Guard a complete scene transaction before any camera, mesh or GPU state changes. */
internal class SceneGeneration {
    var last = 0L
        private set
    private var needsFull = true

    /**
     * [expected] is the scene's meshes in draw order, or null when a delta keeps the order it had:
     * then it may only replace meshes it already has ([held]), and remove none.
     */
    fun validate(generation: Long, full: Boolean, current: () -> Set<String>, held: (String) -> Boolean,
        updates: Set<String>, removed: List<String>, expected: List<String>?) {
        try {
            check(generation > last && (full || (!needsFull && generation == last + 1L))) {
                "Scene resync required: generation gap, stale packet or reset"
            }
            if (expected == null) {
                check(!full && removed.isEmpty() && updates.all(held)) { "Scene resync required: missing referenced mesh" }
                return
            }
            val inventory = if (full) mutableSetOf<String>() else current().toMutableSet()
            for (id in removed) check(inventory.remove(id)) { "Scene resync required: unknown mesh $id" }
            inventory.addAll(updates)
            check(expected.size == expected.toSet().size && inventory == expected.toSet()) {
                "Scene resync required: missing referenced mesh"
            }
        } catch (failure: Throwable) {
            invalidate()
            throw failure
        }
    }

    fun commit(generation: Long) { last = generation; needsFull = false }
    fun invalidate() { needsFull = true }
}
