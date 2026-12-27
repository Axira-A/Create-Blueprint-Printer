package com.vitalink.printer.server;

import java.util.*;

/** Distinct recipes, not individual blocks, are the unit of work when accounting for materials. */
class AllocationQueue<K> {
    record Recipe<K>(Map<K,Long> cost, int weight) {
        Recipe {
            if (weight < 1 || cost.isEmpty() || cost.values().stream().anyMatch(v -> v <= 0))
                throw new IllegalArgumentException("Invalid construction cost");
            cost = Map.copyOf(cost);
        }
    }

    final LinkedHashMap<Recipe<K>, Integer> groups = new LinkedHashMap<>();
    final ArrayDeque<Recipe<K>> ready = new ArrayDeque<>();
    private final Map<Recipe<K>, Integer> printed = new HashMap<>();
    private final Map<K, Long> allocated = new HashMap<>();

    void refill(Map<K, Long> held) {
        ready.clear();
        groups.forEach((recipe, count) -> {
            if (printed.getOrDefault(recipe, 0) < count && affordable(recipe, held) > 0) ready.add(recipe);
        });
    }

    private int affordable(Recipe<K> recipe, Map<K, Long> held) {
        long limit = Integer.MAX_VALUE;
        for (var entry : recipe.cost.entrySet()) {
            long free = held.getOrDefault(entry.getKey(), 0L) - allocated.getOrDefault(entry.getKey(), 0L);
            limit = Math.min(limit, free / entry.getValue());
        }
        return (int) limit;
    }

    private void allocate(Recipe<K> recipe, int count) {
        recipe.cost.forEach((key, amount) -> allocated.merge(key, Math.multiplyExact(amount, count), Math::addExact));
        printed.merge(recipe, count, Math::addExact);
    }

    /** Reserve one short batch of each unfinished recipe. A missing recipe must not starve the others. */
    Map<K, Long> request(Map<K, Long> held, int budget) {
        var demand = new LinkedHashMap<K, Long>();
        groups.forEach((recipe, total) -> {
            int n = Math.min(total - printed.getOrDefault(recipe, 0), Math.max(1, budget / recipe.weight));
            if (n > 0) recipe.cost.forEach((key, count) -> demand.merge(key, Math.multiplyExact(count, n), Math::addExact));
        });
        demand.replaceAll((key, amount) -> amount - (held.getOrDefault(key, 0L) - allocated.getOrDefault(key, 0L)));
        demand.values().removeIf(value -> value <= 0);
        return demand;
    }

    int print(Map<K, Long> held, int credit) {
        int used = 0;
        while (!ready.isEmpty()) {
            Recipe<K> recipe = ready.peek();
            int count = printed.getOrDefault(recipe, 0);
            int available = Math.min(groups.get(recipe) - count, affordable(recipe, held));
            if (available <= 0) {
                ready.remove();
                continue;
            }
            int n = Math.min(available, (credit - used) / recipe.weight);
            if (n <= 0) break;
            allocate(recipe, n);
            used += n * recipe.weight;
            if (n == available) ready.remove();
        }
        return used;
    }

    int[] progress() {
        return groups.keySet().stream().mapToInt(r -> printed.getOrDefault(r, 0)).toArray();
    }

    int restore(int[] saved, Map<K, Long> held) {
        if (saved.length != groups.size()) throw new IllegalStateException("Changed material groups");
        int done = 0;
        int i = 0;
        for (var entry : groups.entrySet()) {
            int n = saved[i++];
            Recipe<K> recipe = entry.getKey();
            if (n < 0 || n > entry.getValue() || n > affordable(recipe, held)) throw new IllegalStateException("Invalid escrow");
            allocate(recipe, n);
            done += n * recipe.weight;
        }
        refill(held);
        return done;
    }
}
