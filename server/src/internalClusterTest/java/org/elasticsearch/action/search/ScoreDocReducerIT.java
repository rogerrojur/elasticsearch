/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.action.search;

import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.plugins.Plugin;
import org.elasticsearch.plugins.PluginsService;
import org.elasticsearch.plugins.SearchPlugin;
import org.elasticsearch.search.SearchService;
import org.elasticsearch.test.ESIntegTestCase;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.elasticsearch.index.query.QueryBuilders.termQuery;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertAcked;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertHitCount;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertNoFailuresAndResponse;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertOrderedSearchHits;

@ESIntegTestCase.ClusterScope(scope = ESIntegTestCase.Scope.TEST, numDataNodes = 0, numClientNodes = 0)
public class ScoreDocReducerIT extends ESIntegTestCase {

    private record Reduction(int topN, boolean finalReduce) {}

    public static class TestPlugin extends Plugin implements SearchPlugin {
        private final List<Reduction> reductions = new CopyOnWriteArrayList<>();
        private final Set<Integer> shards = ConcurrentHashMap.newKeySet();

        @Override
        public ScoreDocReducer.Factory getScoreDocReducerFactory() {
            return request -> "custom".equals(request.preference()) ? this::reduce : null;
        }

        private int[] reduce(List<ScoreDocReducer.Input> inputs, int topN, boolean finalReduce) {
            reductions.add(new Reduction(topN, finalReduce));
            record Candidate(int shard, int inputIndex) {}
            List<Candidate> candidates = new ArrayList<>();
            for (int i = 0; i < inputs.size(); i++) {
                ScoreDocReducer.Input input = inputs.get(i);
                for (int j = 0; j < input.size(); j++) {
                    shards.add(input.shardIndex(j));
                    candidates.add(new Candidate(input.shardIndex(j), i));
                }
            }
            candidates.sort(Comparator.comparingInt(Candidate::shard));
            return candidates.stream().limit(topN).mapToInt(Candidate::inputIndex).toArray();
        }
    }

    @Override
    protected Collection<Class<? extends Plugin>> nodePlugins() {
        return List.of(TestPlugin.class);
    }

    private static TestPlugin plugin(String node) {
        return internalCluster().getInstance(PluginsService.class, node).filterPlugins(TestPlugin.class).findFirst().orElseThrow();
    }

    public void testOnlyCoordinatorReducesOptedInSearch() {
        String dataNode = internalCluster().startNode();
        String coordinator = internalCluster().startCoordinatingOnlyNode(
            Settings.builder().put(SearchService.BATCHED_QUERY_PHASE.getKey(), true).build()
        );
        assertAcked(prepareCreate("test").setSettings(indexSettings(5, 0)).setMapping("tag", "type=keyword"));
        ensureGreen("test");
        // One equal-scoring hit per shard makes the shard index the tie-breaker and the expected page unambiguous.
        for (int shard = 0; shard < 5; shard++) {
            prepareIndex("test").setRouting(routingKeyForShard("test", shard)).setId(Integer.toString(shard)).setSource("tag", "a").get();
        }
        refresh("test");

        TestPlugin plugin = plugin(coordinator);
        assertPage(coordinator, "default", 1);
        assertTrue(plugin.reductions.isEmpty());

        // With batched_reduce_size=2, the first two shards merge, then each additional shard joins the running result.
        assertPage(coordinator, "custom", 4);
        assertEquals(
            List.of(new Reduction(2, false), new Reduction(3, false), new Reduction(3, false), new Reduction(3, true)),
            plugin.reductions
        );
        assertEquals(Set.of(0, 1, 2, 3, 4), plugin.shards);
        assertTrue(plugin(dataNode).reductions.isEmpty());
    }

    private static void assertPage(String coordinator, String preference, int phases) {
        assertNoFailuresAndResponse(
            client(coordinator).prepareSearch("test")
                .setPreference(preference)
                .setSearchType(SearchType.QUERY_THEN_FETCH)
                .setQuery(termQuery("tag", "a"))
                .setFrom(1)
                .setSize(2)
                .setBatchedReduceSize(2),
            response -> {
                assertEquals(phases, response.getNumReducePhases());
                assertHitCount(response, 5);
                assertOrderedSearchHits(response, "1", "2");
            }
        );
    }
}
