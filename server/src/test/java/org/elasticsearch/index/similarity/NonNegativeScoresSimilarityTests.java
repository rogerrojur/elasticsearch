/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.index.similarity;

import org.apache.lucene.index.FieldInvertState;
import org.apache.lucene.search.CollectionStatistics;
import org.apache.lucene.search.TermStatistics;
import org.apache.lucene.search.similarities.Similarity;
import org.apache.lucene.search.similarities.Similarity.SimScorer;
import org.elasticsearch.test.ESTestCase;
import org.hamcrest.Matchers;

public class NonNegativeScoresSimilarityTests extends ESTestCase {

    public void testBasics() {
        Similarity negativeScoresSim = new Similarity() {

            @Override
            public long computeNorm(FieldInvertState state) {
                return state.getLength();
            }

            @Override
            public SimScorer scorer(float boost, CollectionStatistics collectionStats, TermStatistics... termStats) {
                return new SimScorer() {
                    @Override
                    public float score(float freq, long norm) {
                        return freq - 5;
                    }
                };
            }
        };
        Similarity assertingSimilarity = new NonNegativeScoresSimilarity(negativeScoresSim);
        SimScorer scorer = assertingSimilarity.scorer(1f, null);
        assertEquals(2f, scorer.score(7f, 1L), 0f);
        IllegalArgumentException e = expectThrows(IllegalArgumentException.class, () -> scorer.score(2f, 1L));
        assertThat(e.getMessage(), Matchers.containsString("Similarities must not produce negative scores"));
    }

    public void testBulkScoringChecksNegativeScoresInOrder() {
        Similarity similarity = new Similarity() {
            @Override
            public SimScorer scorer(float boost, CollectionStatistics collectionStats, TermStatistics... termStats) {
                return new SimScorer() {
                    @Override
                    public float score(float freq, long norm) {
                        if (norm == 3L) {
                            throw new IllegalStateException("later scoring failure");
                        }
                        return freq - 5;
                    }
                };
            }
        };
        SimScorer scorer = new NonNegativeScoresSimilarity(similarity).scorer(1f, null);
        IllegalArgumentException expected = expectThrows(IllegalArgumentException.class, () -> scorer.score(2f, 2L));
        long[] norms = { 1L, 2L, 3L };
        for (boolean inPlace : new boolean[] { false, true }) {
            float[] freqs = { 7f, 6f, 2f };
            float[] scores = inPlace ? freqs : new float[freqs.length];
            scorer.asBulkSimScorer().score(2, freqs, norms, scores);
            assertEquals(2f, scores[0], 0f);
            assertEquals(1f, scores[1], 0f);

            // The negative score must be reported with the original frequency, before the later exception.
            for (int size : new int[] { 2, 3 }) {
                float[] inputs = { 7f, 2f, 1f };
                IllegalArgumentException actual = expectThrows(
                    IllegalArgumentException.class,
                    () -> scorer.asBulkSimScorer().score(size, inputs, norms, inPlace ? inputs : scores)
                );
                assertEquals(expected.getMessage(), actual.getMessage());
            }
        }
    }
}
