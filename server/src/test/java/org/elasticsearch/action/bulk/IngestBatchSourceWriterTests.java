/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.action.bulk;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.action.DocWriteRequest;
import org.elasticsearch.action.delete.DeleteRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.cluster.metadata.AliasMetadata;
import org.elasticsearch.cluster.metadata.DataStream;
import org.elasticsearch.cluster.metadata.DataStreamTestHelper;
import org.elasticsearch.cluster.metadata.IndexMetadata;
import org.elasticsearch.cluster.metadata.ProjectId;
import org.elasticsearch.cluster.metadata.ProjectMetadata;
import org.elasticsearch.common.io.stream.MockBytesRefRecycler;
import org.elasticsearch.common.recycler.Recycler;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.index.IndexMode;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.index.IndexVersion;
import org.elasticsearch.ingest.IngestService;
import org.elasticsearch.sourcebatch.SourceBatch;
import org.elasticsearch.test.ESTestCase;
import org.junit.After;
import org.junit.Before;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.sameInstance;

/**
 * The writer on its own, without the ingest service or the bulk action around it: a test here plays both, giving the writer
 * the map of each document as its pipelines would have left it, and then the bulk that is left after ingest.
 */
public class IngestBatchSourceWriterTests extends ESTestCase {

    private static final String BATCHED = "batched";
    private static final String BATCHED_ALIAS = "batched-alias";
    private static final String OTHER_BATCHED = "other-batched";
    private static final String NOT_BATCHED = "not-batched";
    private static final String ROUTED_BY_SOURCE = "routed-by-source";
    private static final String DATA_STREAM = "logs-batched";
    private static final String DATA_STREAM_ALIAS = "logs-alias";
    private static final String ALIAS_WITHOUT_WRITE_INDEX = "alias-without-write-index";
    private static final String TIME_SERIES = "metrics-batched";
    private static final String MISSING = "missing";

    private MockBytesRefRecycler recycler;
    private ProjectMetadata project;

    @Before
    public void createProject() {
        // closed after each test, which fails the test if a batch still holds a page of it
        recycler = new MockBytesRefRecycler();
        final IndexMetadata backingIndex = DataStreamTestHelper.createBackingIndex(DATA_STREAM, 1)
            .settings(indexSettings(true).put(IndexMetadata.SETTING_INDEX_UUID, randomUUID()))
            .build();
        final ProjectMetadata.Builder builder = ProjectMetadata.builder(ProjectId.DEFAULT)
            .put(index(BATCHED, true).putAlias(AliasMetadata.builder(BATCHED_ALIAS).writeIndex(true).build()).build(), false)
            .put(index(OTHER_BATCHED, true).putAlias(AliasMetadata.builder(ALIAS_WITHOUT_WRITE_INDEX).build()).build(), false)
            .put(index("another-batched", true).putAlias(AliasMetadata.builder(ALIAS_WITHOUT_WRITE_INDEX).build()).build(), false)
            .put(index(NOT_BATCHED, false).build(), false)
            .put(
                IndexMetadata.builder(ROUTED_BY_SOURCE)
                    .settings(
                        indexSettings(true).put(IndexMetadata.SETTING_INDEX_UUID, randomUUID())
                            .put(IndexSettings.MODE.getKey(), IndexMode.TIME_SERIES.getName())
                            .put(IndexMetadata.INDEX_ROUTING_PATH.getKey(), "dimension")
                            .put(IndexSettings.TIME_SERIES_START_TIME.getKey(), "2026-01-01T00:00:00Z")
                            .put(IndexSettings.TIME_SERIES_END_TIME.getKey(), "2027-01-01T00:00:00Z")
                    )
                    .build(),
                false
            )
            .put(backingIndex, false)
            .put(DataStreamTestHelper.newInstance(DATA_STREAM, List.of(backingIndex.getIndex())));
        builder.put(DATA_STREAM_ALIAS, DATA_STREAM, true, null);
        project = builder.build();
    }

    @After
    public void closeRecycler() {
        recycler.close();
    }

    public void testNoWriterUnlessBatchIndexingIsSupported() {
        assertNull(IngestBatchSourceWriter.create(bulk(request(BATCHED)), project, false, randomBoolean(), recycler));
    }

    public void testNoWriterForASimulatedBulk() {
        final BulkRequest simulated = new SimulateBulkRequest(Map.of(), Map.of(), Map.of(), Map.of(), null);
        simulated.add(request(BATCHED));
        assertNull(newWriter(simulated));
    }

    public void testNoWriterForABulkThatAlreadyHoldsBatches() throws IOException {
        final IndexRequest request = request(BATCHED);
        final BulkRequest bulk = bulk(request);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(request, Map.of("a", 1));
            assertTrue(writer.attach(bulk));
        }
        try {
            assertNull(newWriter(bulk));
        } finally {
            bulk.releasePreBuiltBatches();
        }
    }

    /** Every item has to become a row, so one that is not going to reach the writer rules the writer out before ingest. */
    public void testNoWriterUnlessEveryItemIsAnIndexRequestThatRunsAPipeline() {
        final IndexRequest withoutPipeline = new IndexRequest(BATCHED).source(Map.of("a", 1))
            .setPipeline(IngestService.NOOP_PIPELINE_NAME)
            .setFinalPipeline(IngestService.NOOP_PIPELINE_NAME)
            .isPipelineResolved(true);
        assertNull(newWriter(bulk(request(BATCHED), withoutPipeline)));

        final BulkRequest withDelete = bulk(request(BATCHED));
        withDelete.add(new DeleteRequest(BATCHED, "id"));
        assertNull(newWriter(withDelete));

        final IndexRequest withoutSource = new IndexRequest(BATCHED).setPipeline("pipeline")
            .setFinalPipeline(IngestService.NOOP_PIPELINE_NAME)
            .isPipelineResolved(true);
        assertNull(newWriter(bulk(request(BATCHED), withoutSource)));

        final IndexRequest onlyAFinalPipeline = new IndexRequest(BATCHED).source(Map.of("a", 1))
            .setPipeline(IngestService.NOOP_PIPELINE_NAME)
            .setFinalPipeline("pipeline")
            .isPipelineResolved(true);
        try (IngestBatchSourceWriter writer = newWriter(bulk(request(BATCHED), onlyAFinalPipeline))) {
            assertNotNull(writer);
        }
    }

    /**
     * Documents are rows of the batch of the target that they end up on, in the order that they finish their pipelines, and
     * the bulk gets one batch for each target under its name.
     */
    public void testRowsAreAttachedAsABatchForEachTarget() throws IOException {
        final IndexRequest first = request(BATCHED);
        final IndexRequest second = request(OTHER_BATCHED);
        final IndexRequest third = request(BATCHED);
        final BulkRequest bulk = bulk(first, second, third);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            final int originalLength = first.indexSource().byteLength();
            writer.write(first, Map.of("a", 1, "b", "one"));
            // the request is left as it came until every document is through
            assertFalse(first.indexSource().hasSourceRow());
            assertEquals(originalLength, first.indexSource().byteLength());
            writer.write(second, Map.of("a", 2));
            writer.write(third, Map.of("a", 3, "c", List.of("x", "y")));

            assertTrue(writer.attach(bulk));
        }
        try {
            assertTrue(bulk.hasPreBuiltBatches());
            assertRow(first, 0);
            assertRow(second, 0);
            assertRow(third, 1);
            assertThat(third.indexSource().sourceBatch(), sameInstance(first.indexSource().sourceBatch()));
            assertThat(second.indexSource().sourceBatch(), not(sameInstance(first.indexSource().sourceBatch())));

            final SourceBatch batched = first.indexSource().sourceBatch();
            final SourceBatch otherBatched = second.indexSource().sourceBatch();
            assertEquals(2, batched.docCount());
            assertEquals(1, otherBatched.docCount());
            // the rows read back as what the pipelines left, not as what the requests came with
            assertEquals(Map.of("a", 1, "b", "one"), sourceOfRow(first));
            assertEquals(Map.of("a", 2), sourceOfRow(second));
            assertEquals(Map.of("a", 3, "c", List.of("x", "y")), sourceOfRow(third));

            final Map<String, SourceBatch> batches = bulk.takePreBuiltBatches();
            bulk.setPreBuiltBatches(batches);
            assertThat(batches, aMapWithSize(2));
            assertThat(batches.get(BATCHED), sameInstance(batched));
            assertThat(batches.get(OTHER_BATCHED), sameInstance(otherBatched));
        } finally {
            bulk.releasePreBuiltBatches();
        }
    }

    /**
     * A shard indexes the rows of its batch in their order, so they have to be in the order of the items of the bulk. Rows
     * are in the order in which documents finish their pipelines, which is another when a document waits on a processor
     * that answers later and the document after it does not. Such a bulk gets its sources back.
     */
    public void testRowsOutOfTheOrderOfTheirItemsGetNoBatches() throws IOException {
        final IndexRequest first = request(BATCHED);
        final IndexRequest other = request(OTHER_BATCHED);
        final IndexRequest second = request(BATCHED);
        final BulkRequest bulk = bulk(first, other, second);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(second, Map.of("a", 2));
            writer.write(other, Map.of("a", 3));
            writer.write(first, Map.of("a", 1));
            assertFalse(writer.attach(bulk));
        }
        assertFalse(bulk.hasPreBuiltBatches());
        for (IndexRequest request : List.of(first, other, second)) {
            assertFalse(request.indexSource().hasSourceRow());
        }
        assertEquals(Map.of("a", 1), first.sourceAsMap());
        assertEquals(Map.of("a", 3), other.sourceAsMap());
        assertEquals(Map.of("a", 2), second.sourceAsMap());
    }

    /** Only the order within a batch counts: documents for different targets may finish in any order. */
    public void testRowsOfDifferentBatchesMayFinishInAnyOrder() throws IOException {
        final IndexRequest first = request(BATCHED);
        final IndexRequest other = request(OTHER_BATCHED);
        final IndexRequest second = request(BATCHED);
        final BulkRequest bulk = bulk(first, other, second);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(first, Map.of("a", 1));
            writer.write(second, Map.of("a", 2));
            writer.write(other, Map.of("a", 3));
            assertTrue(writer.attach(bulk));
        }
        try {
            assertRow(first, 0);
            assertRow(second, 1);
            assertRow(other, 0);
        } finally {
            bulk.releasePreBuiltBatches();
        }
    }

    /** The batch of a data stream goes by the name of the data stream, which is what its documents name, not its write index. */
    public void testRowsForADataStreamAreAttachedUnderItsName() throws IOException {
        final IndexRequest first = request(DATA_STREAM);
        final IndexRequest second = request(DATA_STREAM);
        final BulkRequest bulk = bulk(first, second);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(first, Map.of("message", "one"));
            writer.write(second, Map.of("message", "two"));
            assertTrue(writer.attach(bulk));
        }
        try {
            final Map<String, SourceBatch> batches = bulk.takePreBuiltBatches();
            bulk.setPreBuiltBatches(batches);
            assertEquals(List.of(DATA_STREAM), List.copyOf(batches.keySet()));
            assertEquals(2, batches.get(DATA_STREAM).docCount());
        } finally {
            bulk.releasePreBuiltBatches();
        }
    }

    /**
     * A document that ends up where a batch cannot go is serialized, and so is every document after it, whatever its target.
     * The rows that were encoded before it get their sources back when the bulk is attached, and the bulk gets no batches.
     */
    public void testDocumentThatCannotBeARowGivesTheBatchesUp() throws IOException {
        // not created yet, without batch indexing, routed by fields of its source, which a row is not read for, or an alias
        // that names no index to write to
        final String unbatched = randomFrom(MISSING, NOT_BATCHED, ROUTED_BY_SOURCE, ALIAS_WITHOUT_WRITE_INDEX);
        final IndexRequest before = request(BATCHED);
        final IndexRequest culprit = request(unbatched);
        final IndexRequest after = request(BATCHED);
        final BulkRequest bulk = bulk(before, culprit, after);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(before, Map.of("a", 1));

            assertEquals(serializedLength(Map.of("a", 2, "grown", "x")), writer.write(culprit, Map.of("a", 2, "grown", "x")));
            assertEquals(Map.of("a", 2, "grown", "x"), culprit.sourceAsMap());

            assertEquals(serializedLength(Map.of("a", 3)), writer.write(after, Map.of("a", 3)));
            assertFalse(after.indexSource().hasSourceRow());
            assertEquals(Map.of("a", 3), after.sourceAsMap());

            assertFalse(writer.attach(bulk));
        }
        assertFalse(bulk.hasPreBuiltBatches());
        assertFalse(before.indexSource().hasSourceRow());
        // what its pipelines left, which until now only its row held
        assertEquals(Map.of("a", 1), before.sourceAsMap());
    }

    /** An alias and the index that it writes to are two names in the bulk for one index, which cannot have two batches. */
    public void testAliasAndItsIndexDoNotBothTakeABatch() throws IOException {
        final boolean aliasFirst = randomBoolean();
        final IndexRequest first = request(aliasFirst ? BATCHED_ALIAS : BATCHED);
        final IndexRequest second = request(aliasFirst ? BATCHED : BATCHED_ALIAS);
        final BulkRequest bulk = bulk(first, second);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(first, Map.of("a", 1));
            writer.write(second, Map.of("a", 2));
            assertEquals(Map.of("a", 2), second.sourceAsMap());
            assertFalse(writer.attach(bulk));
        }
        assertFalse(bulk.hasPreBuiltBatches());
        assertEquals(Map.of("a", 1), first.sourceAsMap());
    }

    /** An alias of a data stream is a name of its own for the bulk, which the batch goes by. */
    public void testRowsForAnAliasOfADataStreamAreAttachedUnderTheAlias() throws IOException {
        final IndexRequest request = request(DATA_STREAM_ALIAS);
        final BulkRequest bulk = bulk(request);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(request, Map.of("message", "one"));
            assertTrue(writer.attach(bulk));
        }
        try {
            final Map<String, SourceBatch> batches = bulk.takePreBuiltBatches();
            bulk.setPreBuiltBatches(batches);
            assertEquals(List.of(DATA_STREAM_ALIAS), List.copyOf(batches.keySet()));
        } finally {
            bulk.releasePreBuiltBatches();
        }
    }

    /**
     * A name with date math in it is resolved as the bulk is routed, which is later than its documents are encoded, and on
     * another day it gives another name. A batch attached under the name of today would then be one that no item is routed
     * to, so a document for such a name does not take a batch, although the index that it names today does.
     */
    public void testDocumentForANameWithDateMathGivesTheBatchesUp() throws IOException {
        final String today = DateTimeFormatter.ofPattern("uuuu.MM.dd", Locale.ROOT).format(ZonedDateTime.now(ZoneOffset.UTC));
        project = ProjectMetadata.builder(project).put(index("batched-" + today, true).build(), false).build();
        final IndexRequest before = request("batched-" + today);
        final IndexRequest withDateMath = request("<batched-{now/d}>");
        final BulkRequest bulk = bulk(before, withDateMath);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            assertEquals(0, writer.write(before, Map.of("a", 1)));
            assertEquals(serializedLength(Map.of("a", 2)), writer.write(withDateMath, Map.of("a", 2)));
            assertFalse(writer.attach(bulk));
        }
        assertFalse(bulk.hasPreBuiltBatches());
        assertFalse(before.indexSource().hasSourceRow());
        assertEquals(Map.of("a", 1), before.sourceAsMap());
        assertEquals(Map.of("a", 2), withDateMath.sourceAsMap());
    }

    /**
     * A document whose map cannot be encoded fails on its own, as one that cannot be serialized does. It leaves no row
     * behind, so the documents around it stay rows, and the bulk that is left without it keeps its batches.
     */
    public void testDocumentThatCannotBeEncodedLeavesNoRow() throws IOException {
        final IndexRequest before = request(BATCHED);
        final IndexRequest culprit = request(BATCHED);
        final IndexRequest after = request(BATCHED);
        try (IngestBatchSourceWriter writer = newWriter(bulk(before, culprit, after))) {
            writer.write(before, Map.of("a", 1));
            expectThrows(RuntimeException.class, () -> writer.write(culprit, Map.of("a", 2, "unknown", new Object())));
            assertEquals(Map.of("original", true), culprit.sourceAsMap());
            writer.write(after, Map.of("a", 3));

            // the ingest service fails the document, which takes it out of the bulk
            final BulkRequest afterIngest = bulk(before, after);
            assertTrue(writer.attach(afterIngest));
            try {
                assertRow(before, 0);
                assertRow(after, 1);
                assertEquals(2, before.indexSource().sourceBatch().docCount());
                assertEquals(Map.of("a", 1), sourceOfRow(before));
                assertEquals(Map.of("a", 3), sourceOfRow(after));
            } finally {
                afterIngest.releasePreBuiltBatches();
            }
        }
    }

    /** The same name twice is one target, and so is an alias used by every document that writes to its index. */
    public void testDocumentsThatNameAnAliasShareItsBatch() throws IOException {
        final IndexRequest first = request(BATCHED_ALIAS);
        final IndexRequest second = request(BATCHED_ALIAS);
        final BulkRequest bulk = bulk(first, second);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(first, Map.of("a", 1));
            writer.write(second, Map.of("a", 2));
            assertTrue(writer.attach(bulk));
        }
        try {
            final Map<String, SourceBatch> batches = bulk.takePreBuiltBatches();
            bulk.setPreBuiltBatches(batches);
            assertEquals(List.of(BATCHED_ALIAS), List.copyOf(batches.keySet()));
            assertEquals(2, batches.get(BATCHED_ALIAS).docCount());
        } finally {
            bulk.releasePreBuiltBatches();
        }
    }

    /**
     * A document that was encoded may yet fail, when the memory that it grew by is rejected, say. It is then not in the bulk
     * that is left after ingest, which cannot hold a batch with a row that no item holds.
     */
    public void testBulkThatLostADocumentAfterItWasEncodedGetsNoBatches() throws IOException {
        final IndexRequest kept = request(BATCHED);
        final IndexRequest failed = request(BATCHED);
        try (IngestBatchSourceWriter writer = newWriter(bulk(kept, failed))) {
            writer.write(kept, Map.of("a", 1));
            writer.write(failed, Map.of("a", 2));
            final BulkRequest afterIngest = bulk(kept);
            assertFalse(writer.attach(afterIngest));
            assertFalse(afterIngest.hasPreBuiltBatches());
        }
        assertFalse(kept.indexSource().hasSourceRow());
        assertEquals(Map.of("a", 1), kept.sourceAsMap());
    }

    /**
     * A document that failed in its pipelines never reaches the writer, and one that is redirected to a failure store has a
     * document of the failure in its place in the bulk. That one is not a row, so the others cannot stay rows either.
     */
    public void testBulkWithAnItemThatIsNotARowGetsNoBatches() throws IOException {
        final IndexRequest kept = request(BATCHED);
        final IndexRequest redirected = request(BATCHED);
        try (IngestBatchSourceWriter writer = newWriter(bulk(kept, redirected))) {
            writer.write(kept, Map.of("a", 1));
            final BulkRequest afterIngest = bulk(kept, new IndexRequest(BATCHED).source(Map.of("error", "failed")));
            assertFalse(writer.attach(afterIngest));
            assertFalse(afterIngest.hasPreBuiltBatches());
        }
        assertFalse(kept.indexSource().hasSourceRow());
        assertEquals(Map.of("a", 1), kept.sourceAsMap());
    }

    /**
     * A time series data stream picks the backing index of a document by its timestamp, which is read from the map and
     * left on the request, as a row has no source to read it from when the bulk is routed.
     */
    public void testRowsForATimeSeriesDataStreamGetTheirTimestamps() throws IOException {
        addTimeSeriesDataStream(true);
        final IndexRequest asText = timeSeriesRequest();
        final IndexRequest asMillis = timeSeriesRequest();
        final IndexRequest beforeAnyIndex = timeSeriesRequest();
        final BulkRequest bulk = bulk(asText, asMillis, beforeAnyIndex);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(asText, Map.of("@timestamp", "2026-09-01T00:00:00.500Z", "dimension", "a"));
            writer.write(asMillis, Map.of("@timestamp", Instant.parse("2026-03-01T00:00:00Z").toEpochMilli(), "dimension", "b"));
            // no index has it, and it is not for the writer to say whether one is going to be created for it
            writer.write(beforeAnyIndex, Map.of("@timestamp", "2020-01-01T00:00:00Z", "dimension", "c"));
            assertTrue(writer.attach(bulk));
        }
        try {
            // to the second, as the bounds of the indices are
            assertEquals(Instant.parse("2026-09-01T00:00:00Z"), asText.getTimeSeriesTimestamp());
            assertEquals(Instant.parse("2026-03-01T00:00:00Z"), asMillis.getTimeSeriesTimestamp());
            assertEquals(Instant.parse("2020-01-01T00:00:00Z"), beforeAnyIndex.getTimeSeriesTimestamp());
        } finally {
            bulk.releasePreBuiltBatches();
        }
    }

    /**
     * A batch for a time series data stream whose rows do not all have a timestamp that can be read fails as a whole when
     * it is routed. So a document without one is not made a row, and fails on its own when it is routed from its source.
     */
    public void testDocumentForATimeSeriesDataStreamWithoutATimestampGivesTheBatchesUp() throws IOException {
        addTimeSeriesDataStream(true);
        final Map<String, Object> unreadable = randomFrom(
            Map.of("dimension", "b"),
            Map.of("@timestamp", "not a timestamp", "dimension", "b"),
            Map.of("@timestamp", 1.5d, "dimension", "b"),
            Map.of("@timestamp", Map.of("nested", "2026-09-01T00:00:00Z"), "dimension", "b")
        );
        final IndexRequest before = timeSeriesRequest();
        final IndexRequest culprit = timeSeriesRequest();
        final BulkRequest bulk = bulk(before, culprit);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(before, Map.of("@timestamp", "2026-09-01T00:00:00Z", "dimension", "a"));
            assertEquals(serializedLength(unreadable), writer.write(culprit, unreadable));
            assertEquals(unreadable, culprit.sourceAsMap());
            assertNull(culprit.getTimeSeriesTimestamp());
            assertFalse(writer.attach(bulk));
        }
        assertFalse(bulk.hasPreBuiltBatches());
        assertEquals(Map.of("@timestamp", "2026-09-01T00:00:00Z", "dimension", "a"), before.sourceAsMap());
    }

    /**
     * The backing index that a timestamp picks may be one from before a rollover, and need not be like the index that the
     * data stream writes to now. A document for one that cannot be given rows is not made a row.
     */
    public void testDocumentForABackingIndexThatTakesNoBatchesGivesTheBatchesUp() throws IOException {
        addTimeSeriesDataStream(false);
        final IndexRequest forTheWriteIndex = timeSeriesRequest();
        final IndexRequest forTheOlderIndex = timeSeriesRequest();
        final BulkRequest bulk = bulk(forTheWriteIndex, forTheOlderIndex);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            writer.write(forTheWriteIndex, Map.of("@timestamp", "2026-09-01T00:00:00Z", "dimension", "a"));
            assertTrue(forTheWriteIndex.indexSource().hasSource());
            final Map<String, Object> older = Map.of("@timestamp", "2026-03-01T00:00:00Z", "dimension", "b");
            assertEquals(serializedLength(older), writer.write(forTheOlderIndex, older));
            assertEquals(older, forTheOlderIndex.sourceAsMap());
            assertFalse(writer.attach(bulk));
        }
        assertFalse(bulk.hasPreBuiltBatches());
    }

    /** Only a document that is created is given a backing index by its timestamp. Any other goes to the write index. */
    public void testDocumentThatIsNotCreatedIsForTheWriteIndex() throws IOException {
        addTimeSeriesDataStream(false);
        final IndexRequest indexed = timeSeriesRequest().opType(DocWriteRequest.OpType.INDEX);
        final BulkRequest bulk = bulk(indexed);
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            // a timestamp of the older index, which takes no batches
            writer.write(indexed, Map.of("@timestamp", "2026-03-01T00:00:00Z", "dimension", "a"));
            assertTrue(writer.attach(bulk));
        }
        bulk.releasePreBuiltBatches();
    }

    public void testBulkWithNoRowsGetsNoBatches() throws IOException {
        final BulkRequest bulk = bulk(request(BATCHED));
        try (IngestBatchSourceWriter writer = newWriter(bulk)) {
            // every document failed in its pipelines or was dropped
            assertFalse(writer.attach(new BulkRequest()));
            assertFalse(writer.attach(bulk));
        }
        assertFalse(bulk.hasPreBuiltBatches());
    }

    /**
     * The writer is closed when the bulk completes, which it may do with documents still in their pipelines, if one of them
     * fails the whole bulk. A document that finishes afterwards has nothing to be encoded into.
     */
    public void testClosedWriterSerializes() throws IOException {
        final IndexRequest late = request(BATCHED);
        final BulkRequest bulk = bulk(late);
        final IngestBatchSourceWriter writer = newWriter(bulk);
        writer.close();
        assertEquals(serializedLength(Map.of("a", 2)), writer.write(late, Map.of("a", 2)));
        assertEquals(Map.of("a", 2), late.sourceAsMap());
        assertFalse(writer.attach(bulk));
        assertFalse(bulk.hasPreBuiltBatches());
        writer.close();
    }

    /**
     * A document that was encoded before the writer was closed has lost its row, and its request still holds the source
     * that it came with, not what its pipelines left. There is nothing to index for it, so the bulk must not go on.
     */
    public void testClosedWriterWithRowsHasNothingToAttach() {
        final IndexRequest early = request(BATCHED);
        final IndexRequest late = request(BATCHED);
        final BulkRequest bulk = bulk(early, late);
        final IngestBatchSourceWriter writer = newWriter(bulk);
        writer.write(early, Map.of("a", 1));
        writer.close();
        writer.write(late, Map.of("a", 2));
        // what makes going on wrong: the pipelines ran, and this is not what they left
        assertEquals(Map.of("original", true), early.sourceAsMap());
        final IllegalStateException e = expectThrows(IllegalStateException.class, () -> writer.attach(bulk));
        assertThat(e.getMessage(), containsString("closed"));
        assertFalse(bulk.hasPreBuiltBatches());
    }

    /**
     * A batch takes a row a column at a time, and one that fails part-way, other than for a value that it refuses, has the
     * row in some columns and not in others. The next row would be put together from the values of two documents, so the
     * writer encodes nothing more, and the bulk has nothing to be indexed from: not the batch, and not the rows of it as
     * sources. Here the batch fails for want of a page, as it copies a string that needs another one.
     */
    public void testBatchThatFailsAsItTakesARowIsNotAttached() {
        final IndexRequest before = request(BATCHED);
        final IndexRequest culprit = request(BATCHED);
        final IndexRequest after = request(BATCHED);
        final AtomicBoolean outOfPages = new AtomicBoolean();
        final Recycler<BytesRef> failing = new Recycler<>() {
            @Override
            public V<BytesRef> obtain() {
                if (outOfPages.get()) {
                    throw new IllegalStateException("out of pages");
                }
                return recycler.obtain();
            }

            @Override
            public int pageSize() {
                return recycler.pageSize();
            }
        };
        final BulkRequest bulk = bulk(before, culprit, after);
        try (IngestBatchSourceWriter writer = IngestBatchSourceWriter.create(bulk, project, true, randomBoolean(), failing)) {
            // in the order of the columns, so that [a] has the row of the culprit when [s] fails
            writer.write(before, orderedMap("a", 1, "s", "one"));
            outOfPages.set(true);
            final IllegalStateException failure = expectThrows(
                IllegalStateException.class,
                () -> writer.write(culprit, orderedMap("a", 2, "s", "x".repeat(recycler.pageSize() * 3)))
            );
            assertEquals("out of pages", failure.getMessage());
            outOfPages.set(false);

            // not a row, which would have the [a] of the culprit
            final Map<String, Object> source = orderedMap("a", 3, "s", "three");
            assertEquals(serializedLength(source), writer.write(after, source));
            assertFalse(after.indexSource().hasSourceRow());
            assertEquals(source, after.sourceAsMap());

            // the ingest service fails the culprit, which takes it out of the bulk
            final BulkRequest afterIngest = bulk(before, after);
            final IllegalStateException e = expectThrows(IllegalStateException.class, () -> writer.attach(afterIngest));
            assertSame(failure, e.getCause());
            assertFalse(afterIngest.hasPreBuiltBatches());
            assertFalse(before.indexSource().hasSourceRow());
        }
    }

    private static Map<String, Object> orderedMap(String firstKey, Object firstValue, String secondKey, Object secondValue) {
        final Map<String, Object> map = new LinkedHashMap<>();
        map.put(firstKey, firstValue);
        map.put(secondKey, secondValue);
        return map;
    }

    /**
     * A row has no length to return, whatever its document holds. The ingest service charges a bulk for a document by how
     * much the length that is returned exceeds that of the source that it came with, and counts the length as produced by
     * its pipelines, so a document that becomes a row is not charged for and adds nothing of its source to that count.
     * Neither is right, and this is here to be changed along with the writer once it has a size to give for a row.
     */
    public void testRowHasNoLength() {
        final IndexRequest small = request(BATCHED);
        final IndexRequest large = request(BATCHED);
        try (IngestBatchSourceWriter writer = newWriter(bulk(small, large))) {
            assertEquals(0, writer.write(small, Map.of("a", 1)));
            assertEquals(0, writer.write(large, Map.of("a", 2, "grown", "x".repeat(recycler.pageSize() * 3))));
        }
    }

    private IngestBatchSourceWriter newWriter(BulkRequest bulk) {
        return IngestBatchSourceWriter.create(bulk, project, true, randomBoolean(), recycler);
    }

    private static Settings.Builder indexSettings(boolean batched) {
        return Settings.builder()
            .put(IndexMetadata.SETTING_VERSION_CREATED, IndexVersion.current())
            .put(IndexMetadata.SETTING_NUMBER_OF_SHARDS, 1)
            .put(IndexMetadata.SETTING_NUMBER_OF_REPLICAS, 0)
            .put(IndexSettings.BATCH_INDEXING.getKey(), batched);
    }

    private static IndexMetadata.Builder index(String name, boolean batched) {
        return IndexMetadata.builder(name).settings(indexSettings(batched).put(IndexMetadata.SETTING_INDEX_UUID, randomUUID()));
    }

    /** A request as it reaches ingest: with the source that it came with, which is not what its pipelines leave. */
    private static IndexRequest request(String index) {
        return new IndexRequest(index).id(randomAlphaOfLength(8))
            .source(Map.of("original", true))
            .setPipeline("pipeline")
            .setFinalPipeline(IngestService.NOOP_PIPELINE_NAME)
            .isPipelineResolved(true);
    }

    private static IndexRequest timeSeriesRequest() {
        return request(TIME_SERIES).opType(DocWriteRequest.OpType.CREATE);
    }

    /**
     * Adds a time series data stream with two backing indices: the first half of 2026 in an older one, and the second half
     * in the one that it writes to now, which is routed by its dimensions and indexes from batches.
     *
     * @param olderTakesBatches whether the older index is like the newer; if not it is routed by fields of the source, or
     *     does not index from batches
     */
    private void addTimeSeriesDataStream(boolean olderTakesBatches) {
        final boolean olderRoutedByDimensions = olderTakesBatches || randomBoolean();
        final boolean olderBatched = olderTakesBatches || olderRoutedByDimensions == false && randomBoolean();
        final IndexMetadata older = timeSeriesBackingIndex(1, "2026-01-01T00:00:00Z", "2026-07-01T00:00:00Z", olderRoutedByDimensions)
            .settings(timeSeriesSettings("2026-01-01T00:00:00Z", "2026-07-01T00:00:00Z", olderRoutedByDimensions, olderBatched))
            .build();
        final IndexMetadata newer = timeSeriesBackingIndex(2, "2026-07-01T00:00:00Z", "2027-01-01T00:00:00Z", true).build();
        project = ProjectMetadata.builder(project)
            .put(older, false)
            .put(newer, false)
            .put(
                DataStream.builder(TIME_SERIES, List.of(older.getIndex(), newer.getIndex()))
                    .setGeneration(2)
                    .setIndexMode(IndexMode.TIME_SERIES)
                    .build()
            )
            .build();
    }

    private static IndexMetadata.Builder timeSeriesBackingIndex(int generation, String start, String end, boolean routedByDimensions) {
        return DataStreamTestHelper.createBackingIndex(TIME_SERIES, generation)
            .settings(timeSeriesSettings(start, end, routedByDimensions, true));
    }

    private static Settings.Builder timeSeriesSettings(String start, String end, boolean routedByDimensions, boolean batched) {
        return indexSettings(batched).put(IndexMetadata.SETTING_INDEX_UUID, randomUUID())
            .put(IndexSettings.MODE.getKey(), IndexMode.TIME_SERIES.getName())
            .putList(routedByDimensions ? IndexMetadata.INDEX_DIMENSIONS.getKey() : IndexMetadata.INDEX_ROUTING_PATH.getKey(), "dimension")
            .put(IndexSettings.TIME_SERIES_START_TIME.getKey(), start)
            .put(IndexSettings.TIME_SERIES_END_TIME.getKey(), end);
    }

    private static BulkRequest bulk(IndexRequest... requests) {
        final BulkRequest bulk = new BulkRequest();
        for (IndexRequest request : requests) {
            bulk.add(request);
        }
        return bulk;
    }

    private static long serializedLength(Map<String, Object> source) {
        return new IndexRequest("index").source(source).indexSource().byteLength();
    }

    private static void assertRow(IndexRequest request, int row) {
        assertTrue(request.indexSource().hasSourceRow());
        assertEquals(row, request.indexSource().rowIndex());
        assertEquals(0, request.indexSource().byteLength());
    }

    /** The row of {@code request} as a map, read from a copy so that the request keeps its row. */
    private static Map<String, Object> sourceOfRow(IndexRequest request) throws IOException {
        final IndexRequest copy = new IndexRequest(request.index());
        copy.indexSource().setSourceRow(request.indexSource().sourceBatch(), request.indexSource().rowIndex(), request.getContentType());
        copy.indexSource().ensureInlineSource();
        return copy.sourceAsMap();
    }
}
