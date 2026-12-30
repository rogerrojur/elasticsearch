/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.action.search;

import org.apache.lucene.search.ScoreDoc;
import org.elasticsearch.core.Nullable;

import java.util.List;

/**
 * Merges score-sorted top hits on the coordinating node. Elasticsearch still collects hit counts, max score and
 * shard statistics and fetches the selected documents. Calls for a search are serialized but may run on different threads.
 */
@FunctionalInterface
public interface ScoreDocReducer {
    /**
     * Returns exactly {@code topN} input list indices, one per hit in descending score order. Break ties by ascending
     * shard index and then document ID. Each index consumes the next hit of that input. For example, {@code [1, 0, 1]}
     * takes the first hit of the second list, the first hit of the first list, and the next hit of the second list.
     * A list may itself contain a previous partial reduction spanning multiple shards.
     *
     * <p>{@code topN} is the smaller of the available hit count and the search window (from plus size).
     * Elasticsearch applies the offset once, after the final merge. Do not retain the inputs. Exceptions fail the search.
     */
    int[] reduce(List<Input> inputs, int topN, boolean finalReduce);

    /** A read-only view of one sorted list. Shard indices are global to the search. */
    final class Input {
        private final ScoreDoc[] hits;

        Input(ScoreDoc[] hits) {
            this.hits = hits;
        }

        public int size() {
            return hits.length;
        }

        public float score(int index) {
            return hits[index].score;
        }

        public int shardIndex(int index) {
            return hits[index].shardIndex;
        }

        public int doc(int index) {
            return hits[index].doc;
        }
    }

    @FunctionalInterface
    interface Factory {
        /**
         * Called before shard dispatch for eligible multi-shard searches. Return {@code null} to keep the default
         * behavior, including data-node batching. Do not modify or retain the request.
         */
        @Nullable
        ScoreDocReducer create(SearchRequest request);
    }
}
