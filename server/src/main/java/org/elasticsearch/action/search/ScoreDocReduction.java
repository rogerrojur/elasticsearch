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
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TopFieldDocs;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.tasks.TaskCancelledException;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** A request-scoped coordinator reduction, selected before any shard can merge its results on a data node. */
record ScoreDocReduction(ScoreDocReducer reducer, Supplier<Boolean> isCancelled) {
    @Nullable
    static ScoreDocReduction select(
        @Nullable ScoreDocReducer.Factory factory,
        SearchRequest request,
        int numShards,
        boolean hasRemoteClusters,
        Supplier<Boolean> isCancelled
    ) {
        if (factory == null
            || numShards < 2
            || hasRemoteClusters
            || request.getLocalClusterAlias() != null
            || request.isFinalReduce() == false
            || request.searchType() != SearchType.QUERY_THEN_FETCH
            || request.scroll() != null) {
            return null;
        }
        SearchSourceBuilder source = request.source();
        if (source != null
            && (source.size() == 0
                || source.sorts() != null
                || source.searchAfter() != null
                || source.pointInTimeBuilder() != null
                || source.slice() != null
                || source.collapse() != null
                || source.suggest() != null
                || source.aggregations() != null
                || source.rankBuilder() != null
                || source.retriever() != null
                || source.knnSearch().isEmpty() == false
                || source.subSearches().size() > 1
                || source.rescores() != null
                || source.profile())) {
            return null;
        }
        ScoreDocReducer reducer = factory.create(request);
        return reducer == null ? null : new ScoreDocReduction(reducer, isCancelled);
    }

    ScoreDoc[] reduce(List<TopDocs> inputs, int from, int size, boolean finalReduce) {
        checkCancelled();
        List<ScoreDocReducer.Input> views = new ArrayList<>(inputs.size());
        long candidates = 0;
        for (TopDocs docs : inputs) {
            if (docs instanceof TopFieldDocs && docs.scoreDocs.length != 0) {
                throw new IllegalStateException("cannot reduce field-sorted hits with a score doc reducer");
            }
            candidates += docs.scoreDocs.length;
            views.add(new ScoreDocReducer.Input(docs.scoreDocs));
        }
        int topN = Math.toIntExact(Math.min((long) from + size, candidates));
        int[] order = reducer.reduce(List.copyOf(views), topN, finalReduce);
        checkCancelled();
        if (order == null || order.length != topN) {
            throw new IllegalStateException("score doc reducer returned an invalid number of hits");
        }
        return selectPage(inputs, order, from);
    }

    private void checkCancelled() {
        if (isCancelled.get()) {
            throw new TaskCancelledException("search cancelled during score doc reduction");
        }
    }

    // If any omitted hit beats the last selected hit, the first remaining hit of its sorted list does too.
    // Checking these heads avoids repeating the k-way merge.
    private static ScoreDoc[] selectPage(List<TopDocs> inputs, int[] order, int from) {
        int[] positions = new int[inputs.size()];
        ScoreDoc[] page = new ScoreDoc[Math.max(0, order.length - from)];
        ScoreDoc last = null;
        for (int i = 0; i < order.length; i++) {
            int index = order[i];
            if (index < 0 || index >= inputs.size() || positions[index] >= inputs.get(index).scoreDocs.length) {
                throw new IllegalStateException("score doc reducer selected an invalid input");
            }
            ScoreDoc hit = inputs.get(index).scoreDocs[positions[index]++];
            if (last != null && precedes(hit, last)) {
                throw new IllegalStateException("score doc reducer returned out-of-order hits");
            }
            if (i >= from) {
                page[i - from] = hit;
            }
            last = hit;
        }
        if (last != null) {
            for (int i = 0; i < inputs.size(); i++) {
                ScoreDoc[] hits = inputs.get(i).scoreDocs;
                if (positions[i] < hits.length && precedes(hits[positions[i]], last)) {
                    throw new IllegalStateException("score doc reducer skipped a competitive hit");
                }
            }
        }
        return page;
    }

    private static boolean precedes(ScoreDoc left, ScoreDoc right) {
        // Lucene treats positive and negative zero as a tie.
        if (left.score != right.score) {
            return left.score > right.score;
        }
        return left.shardIndex == right.shardIndex ? left.doc < right.doc : left.shardIndex < right.shardIndex;
    }
}
