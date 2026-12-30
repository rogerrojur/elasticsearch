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
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.TopFieldDocs;
import org.apache.lucene.search.TotalHits;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.search.aggregations.AggregationBuilders;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.collapse.CollapseBuilder;
import org.elasticsearch.search.suggest.SuggestBuilder;
import org.elasticsearch.tasks.TaskCancelledException;
import org.elasticsearch.tasks.TaskId;
import org.elasticsearch.test.ESTestCase;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class ScoreDocReductionTests extends ESTestCase {
    public void testIneligibleRequestsDoNotConsultPlugin() {
        ScoreDocReducer.Factory unexpected = request -> { throw new AssertionError("unexpected selection"); };
        SearchRequest plain = new SearchRequest();
        assertNull(ScoreDocReduction.select(null, plain, 2, false, () -> false));
        assertNull(ScoreDocReduction.select(request -> null, plain, 2, false, () -> false));
        assertNull(ScoreDocReduction.select(unexpected, plain, 1, false, () -> false));
        assertNull(ScoreDocReduction.select(unexpected, plain, 2, true, () -> false));
        for (SearchRequest request : List.of(
            new SearchRequest().scroll(TimeValue.timeValueMinutes(1)),
            new SearchRequest().searchType(SearchType.DFS_QUERY_THEN_FETCH),
            SearchRequest.subSearchRequest(TaskId.EMPTY_TASK_ID, plain, new String[] { "test" }, plain.indicesOptions(), "remote", 1L, true)
        )) {
            assertNull(ScoreDocReduction.select(unexpected, request, 2, false, () -> false));
        }
        for (SearchSourceBuilder source : List.of(
            new SearchSourceBuilder().size(0),
            new SearchSourceBuilder().sort("date"),
            new SearchSourceBuilder().searchAfter(new Object[] { 1 }),
            new SearchSourceBuilder().collapse(new CollapseBuilder("category")),
            new SearchSourceBuilder().aggregation(AggregationBuilders.max("max").field("value")),
            new SearchSourceBuilder().suggest(new SuggestBuilder()),
            new SearchSourceBuilder().profile(true)
        )) {
            assertNull(ScoreDocReduction.select(unexpected, new SearchRequest().source(source), 2, false, () -> false));
        }
    }

    public void testInvalidWindowsFailBeforeFetch() {
        var a = new ScoreDoc(1, 4, 2);
        var b = new ScoreDoc(2, 3, 2);
        var c = new ScoreDoc(3, 3, 4);
        var total = new TotalHits(2, TotalHits.Relation.EQUAL_TO);
        var inputs = List.of(new TopDocs(total, new ScoreDoc[] { a, b }), new TopDocs(total, new ScoreDoc[] { c }));
        for (int[] order : new int[][] { null, { 0 }, { 0, 0, 1 }, { 0, -1 }, { 0, 2 }, { 1, 1 }, { 1, 0 }, { 0, 1 } }) {
            var reduction = new ScoreDocReduction((docs, topN, last) -> order, () -> false);
            expectThrows(IllegalStateException.class, () -> reduction.reduce(inputs, 1, 1, true));
        }
        var reduction = new ScoreDocReduction((docs, topN, last) -> { throw new AssertionError(); }, () -> false);
        var fields = new TopFieldDocs(total, new ScoreDoc[] { a }, new SortField[] { SortField.FIELD_DOC });
        expectThrows(IllegalStateException.class, () -> reduction.reduce(List.of(fields), 0, 1, true));
    }

    public void testSignedZeroAndShortPages() {
        var a = new ScoreDoc(9, -0f, 1);
        var b = new ScoreDoc(1, 0f, 2);
        var total = new TotalHits(1, TotalHits.Relation.EQUAL_TO);
        var inputs = List.of(new TopDocs(total, new ScoreDoc[] { b }), new TopDocs(total, new ScoreDoc[] { a }));
        var reduction = new ScoreDocReduction((docs, topN, last) -> {
            assertEquals(2, topN);
            return new int[] { 1, 0 };
        }, () -> false);
        for (int from = 0; from <= 3; from++) {
            ScoreDoc[] expected = TopDocs.merge(from, 3, inputs.toArray(TopDocs[]::new)).scoreDocs;
            assertArrayEquals(expected, reduction.reduce(inputs, from, 3, true));
        }
    }

    public void testRandomWindowsMatchLucene() {
        // Compare a full sort in the plugin with Lucene's merge, including ties, empty lists and pages past the end.
        record Hit(int input, int shard, int doc, float score) {}
        ScoreDocReduction reduction = new ScoreDocReduction((inputs, topN, last) -> {
            List<Hit> hits = new ArrayList<>();
            for (int i = 0; i < inputs.size(); i++) {
                var input = inputs.get(i);
                for (int j = 0; j < input.size(); j++) {
                    hits.add(new Hit(i, input.shardIndex(j), input.doc(j), input.score(j)));
                }
            }
            hits.sort(Comparator.comparingDouble(Hit::score).reversed().thenComparingInt(Hit::shard).thenComparingInt(Hit::doc));
            return hits.stream().limit(topN).mapToInt(Hit::input).toArray();
        }, () -> false);
        for (int round = 0; round < 100; round++) {
            TopDocs[] shards = new TopDocs[between(1, 10)];
            for (int i = 0; i < shards.length; i++) {
                ScoreDoc[] docs = new ScoreDoc[between(0, 10)];
                for (int doc = 0; doc < docs.length; doc++) {
                    docs[doc] = new ScoreDoc(doc, between(0, 4), 2 * (shards.length - i));
                }
                Arrays.sort(docs, Comparator.comparingDouble((ScoreDoc hit) -> hit.score).reversed());
                shards[i] = new TopDocs(new TotalHits(docs.length, TotalHits.Relation.EQUAL_TO), docs);
            }
            int from = between(0, 20);
            int size = between(1, 10);
            assertArrayEquals(TopDocs.merge(from, size, shards).scoreDocs, reduction.reduce(List.of(shards), from, size, true));
        }
    }

    public void testCancellationDuringReduction() {
        var cancelled = new AtomicBoolean();
        var reduction = new ScoreDocReduction((docs, topN, last) -> {
            cancelled.set(true);
            return new int[0];
        }, cancelled::get);
        expectThrows(TaskCancelledException.class, () -> reduction.reduce(List.of(), 0, 1, true));
    }
}
