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
import org.elasticsearch.ElasticsearchGenerationException;
import org.elasticsearch.action.DocWriteRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.cluster.metadata.DataStream;
import org.elasticsearch.cluster.metadata.IndexAbstraction;
import org.elasticsearch.cluster.metadata.IndexMetadata;
import org.elasticsearch.cluster.metadata.ProjectMetadata;
import org.elasticsearch.cluster.routing.IndexRouting;
import org.elasticsearch.common.recycler.Recycler;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.core.Releasables;
import org.elasticsearch.escf.EscfBatch;
import org.elasticsearch.escf.EscfEncoder;
import org.elasticsearch.index.Index;
import org.elasticsearch.index.IndexMode;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.ingest.IngestService;
import org.elasticsearch.ingest.IngestedSourceWriter;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;
import org.elasticsearch.simdjson.JsonParsingException;
import org.elasticsearch.sourcebatch.SourceBatch;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Encodes the documents of a bulk into ESCF batches as their ingest pipelines finish, straight from the maps that
 * the pipelines leave, so that a document that is going to be indexed from a batch is not serialized only to be parsed
 * into the batch when it is routed. There is one batch for each index abstraction that the documents end up targeting,
 * and once every document is through its pipelines {@link #attach} hands the batches to the bulk as pre-built batches,
 * which is the form that the rest of the bulk action already routes.
 *
 * <p>That form is all or nothing: every item of the bulk has to be a row of a batch. So the bulk has to be one whose
 * items all run pipelines, which {@link #create} checks before any does, and every document has to end up on a target
 * that takes a batch, which is only known once its pipelines are done, as they may reroute it. The first document that
 * does not gives the batches up: it and the documents after it are serialized as they would be without this, and
 * {@link #attach} turns the rows that were already encoded back into sources.
 *
 * <p>A row has no length to return for its document, so {@link #write} returns zero for one. The bulk is then not
 * charged for what its pipelines added to the document, nor for the memory of the batches, and the bytes that the
 * pipelines are counted to have produced leave the source of the document out. A document that is serialized is charged
 * and counted as it is without this.
 *
 * <p>Documents finish their pipelines on any thread, so everything here takes the one lock of the writer.
 */
final class IngestBatchSourceWriter implements IngestedSourceWriter, Releasable {

    private static final Logger logger = LogManager.getLogger(IngestBatchSourceWriter.class);

    /** The batch being built for an index abstraction, and the request of each of its rows. */
    private static final class Target implements Releasable {
        final EscfEncoder encoder;
        /** The data stream, if it is one that picks the backing index of a document by its timestamp, or {@code null}. */
        @Nullable
        final DataStream timeSeriesDataStream;
        /** Whether each backing index that a timestamp has picked so far can be given the rows of a batch. */
        final Map<Index, Boolean> backingIndicesTakeBatches = new HashMap<>();
        final List<IndexRequest> requestsByRow = new ArrayList<>();

        Target(EscfEncoder encoder, @Nullable DataStream timeSeriesDataStream) {
            this.encoder = encoder;
            this.timeSeriesDataStream = timeSeriesDataStream;
        }

        @Override
        public void close() {
            encoder.close();
        }
    }

    private final ProjectMetadata project;
    private final Recycler<BytesRef> recycler;
    private final boolean floatArrayColumns;

    /** The target of each index name that a document was seen with, empty for a name that does not take a batch. */
    private final Map<String, Optional<Target>> targetsByIndexName = new HashMap<>();
    private final Map<String, Target> targetsByAbstraction = new HashMap<>();
    /** The target that writes to each index, as two abstractions of one bulk must not both hold a batch for an index. */
    private final Map<Index, Target> targetsByWriteIndex = new HashMap<>();
    private int rows;
    /** Set once a document could not be encoded into a batch, from when on documents are serialized. */
    private boolean givenUp;
    /** What a batch threw as it took a row, other than for a value of the row that it refuses, if any did. */
    @Nullable
    private RuntimeException commitFailure;
    private boolean closed;

    private IngestBatchSourceWriter(ProjectMetadata project, Recycler<BytesRef> recycler, boolean floatArrayColumns) {
        this.project = project;
        this.recycler = recycler;
        this.floatArrayColumns = floatArrayColumns;
    }

    /**
     * Returns a writer for the documents of {@code bulkRequest}, or {@code null} if the bulk cannot end up as one of only
     * rows: batch indexing is not supported, the bulk is simulated or already holds batches, or an item of it is not an
     * index request with a source that is going to run a pipeline.
     */
    @Nullable
    static IngestBatchSourceWriter create(
        BulkRequest bulkRequest,
        ProjectMetadata project,
        boolean batchIndexingSupported,
        boolean floatArrayColumns,
        Recycler<BytesRef> recycler
    ) {
        if (batchIndexingSupported == false || bulkRequest.isSimulated() || bulkRequest.hasPreBuiltBatches()) {
            return null;
        }
        for (DocWriteRequest<?> request : bulkRequest.requests()) {
            if (request instanceof IndexRequest indexRequest
                && BulkBatchEncoders.isItemBatchEligible(indexRequest)
                && IngestService.hasPipeline(indexRequest)) {
                continue;
            }
            return null;
        }
        return new IngestBatchSourceWriter(project, recycler, floatArrayColumns);
    }

    @Override
    public long write(IndexRequest request, Map<String, Object> source) {
        synchronized (this) {
            final Target target = givenUp || closed ? null : target(request.index());
            if (target != null && (target.timeSeriesDataStream == null || resolveTimestamp(target, request, source))) {
                return encode(target, request, source);
            }
            if (givenUp == false) {
                logger.debug("document for [{}] does not take a batch, serializing the rest of the bulk", request.index());
                givenUp = true;
            }
        }
        // touches nothing of the writer, so documents that finish on different threads need not wait for one another
        return SERIALIZE.write(request, source);
    }

    private long encode(Target target, IndexRequest request, Map<String, Object> source) {
        assert Thread.holdsLock(this);
        try {
            target.encoder.encodeToScratch(source);
        } catch (IOException e) {
            // only from serializing a map that the encoder does not walk, which is what serializing it here would throw
            throw new ElasticsearchGenerationException("Failed to generate the source document", e);
        }
        try {
            target.encoder.commitScratchTo(0);
        } catch (JsonParsingException e) {
            // the one failure that the encoder recovers from: the row is discarded, and the batch is as it was
            throw e;
        } catch (RuntimeException e) {
            // Some columns of the batch may have the row and others not, and the next row would be put together from the
            // values of two documents. The rows before it cannot be trusted either, so there is nothing to index.
            commitFailure = e;
            givenUp = true;
            throw e;
        }
        target.requestsByRow.add(request);
        rows++;
        // a row has no length to return
        return 0;
    }

    /**
     * Reads the timestamp of a document for a time series data stream, which picks the backing index of the document, and
     * records it on the request, where it is looked for when the bulk is routed. A row has no source to read it from by
     * then, and a batch whose rows do not all have a timestamp that can be read fails as a whole rather than document by
     * document.
     *
     * @return whether the document can be a row: it has a timestamp that can be read, and the backing index that the
     *     timestamp picks can be given the rows of a batch as the index that the data stream writes to now can
     */
    private boolean resolveTimestamp(Target target, IndexRequest request, Map<String, Object> source) {
        final Object rawTimestamp = source.get(DataStream.TIMESTAMP_FIELD_NAME);
        if (rawTimestamp == null) {
            return false;
        }
        final Instant timestamp;
        try {
            timestamp = DataStream.getCanonicalTimestampBound(DataStream.getTimestampFromRawValue(rawTimestamp));
        } catch (DataStream.TimestampError e) {
            // the document fails with this when it is routed from its source
            return false;
        }
        if (request.opType() == DocWriteRequest.OpType.CREATE) {
            // No index for the timestamp is no reason to refuse: one may be created for it, like the index that is written to
            // now, and if not the document fails when it is routed, row or not.
            final Index backingIndex = target.timeSeriesDataStream.selectTimeSeriesWriteIndex(timestamp, project);
            if (backingIndex != null
                && target.backingIndicesTakeBatches.computeIfAbsent(backingIndex, index -> takesBatches(project.index(index))) == false) {
                return false;
            }
        }
        request.setTimeSeriesTimestamp(timestamp);
        return true;
    }

    /** Whether documents can be given to {@code indexMetadata} as the rows of a batch. */
    private static boolean takesBatches(@Nullable IndexMetadata indexMetadata) {
        if (indexMetadata == null || IndexSettings.isBatchIndexingEnabled(indexMetadata.getSettings()) == false) {
            return false;
        }
        final IndexRouting routing = IndexRouting.fromIndexMetadata(indexMetadata);
        // not if it is routed by fields of the source, which a row is not read for
        return routing instanceof IndexRouting.ExtractFromSource == false
            || routing instanceof IndexRouting.ExtractFromSource.ForIndexDimensions;
    }

    /** The target that documents for {@code indexName} are encoded for, or {@code null} if they cannot be rows of a batch. */
    @Nullable
    private Target target(String indexName) {
        return targetsByIndexName.computeIfAbsent(indexName, name -> Optional.ofNullable(resolveTarget(name))).orElse(null);
    }

    @Nullable
    private Target resolveTarget(String indexName) {
        final IndexAbstraction abstraction = project.getIndicesLookup().get(indexName);
        if (abstraction == null) {
            // Not created yet, which the bulk action does only after ingest. Or a name with date math in it, which is not the
            // name of anything: it is resolved again as the bulk is routed, at a later time, and may then give another name
            // than a batch would have been attached under here.
            return null;
        }
        final Index writeIndex = abstraction.getWriteIndex();
        final IndexMetadata indexMetadata = writeIndex == null ? null : project.index(writeIndex);
        if (takesBatches(indexMetadata) == false) {
            return null;
        }
        Target target = targetsByAbstraction.get(abstraction.getName());
        if (target != null) {
            return target;
        }
        if (targetsByWriteIndex.containsKey(writeIndex)) {
            // an alias and its index, say: one index, but two batches
            return null;
        }
        target = new Target(
            // Not the direct walk of JSON, whose parser belongs to the thread that creates the encoder: a map that is not
            // walked is serialized and parsed on whichever thread finishes the document.
            new EscfEncoder(recycler, false, BulkBatchEncoders.floatElementPaths(indexMetadata), floatArrayColumns),
            timeSeriesDataStream(abstraction)
        );
        targetsByAbstraction.put(abstraction.getName(), target);
        targetsByWriteIndex.put(writeIndex, target);
        return target;
    }

    @Nullable
    private DataStream timeSeriesDataStream(IndexAbstraction abstraction) {
        final DataStream dataStream = DataStream.resolveDataStream(abstraction, project);
        return dataStream != null && IndexMode.isTsdb(dataStream.getIndexMode()) ? dataStream : null;
    }

    /**
     * Gives the rows that were encoded to {@code bulkRequest}, which is what is left of the bulk after ingest: as pre-built
     * batches if every item of it is a row, and else as the source of each of their items again. To be called once, when
     * every document is through its pipelines.
     *
     * @return whether the bulk now holds batches, which it owns
     * @throws IllegalStateException if the writer was closed after it had encoded documents, or if a batch failed as it took a
     *     row, as its rows are then not known to be those of the documents
     */
    synchronized boolean attach(BulkRequest bulkRequest) throws IOException {
        if (commitFailure != null) {
            throw new IllegalStateException("a batch failed as it took a document, with [" + rows + "] encoded", commitFailure);
        }
        if (closed && rows > 0) {
            // The rows went with the encoders, and their requests still hold the sources that they came with rather than what their
            // pipelines left, so there is nothing to index for them. The writer is closed as its bulk completes, and a bulk that
            // completed with a failure while documents were still in their pipelines is not executed, so this is not expected.
            throw new IllegalStateException("closed with [" + rows + "] documents encoded, which are lost");
        }
        if (rows == 0 || closed) {
            return false;
        }
        final Map<String, SourceBatch> batches = new HashMap<>();
        boolean success = false;
        try {
            for (Map.Entry<String, Target> entry : targetsByAbstraction.entrySet()) {
                final Target target = entry.getValue();
                if (target.requestsByRow.isEmpty()) {
                    continue;
                }
                final EscfBatch batch = target.encoder.buildPartition(0);
                batches.put(entry.getKey(), batch);
                assert batch.docCount() == target.requestsByRow.size();
                for (int row = 0; row < target.requestsByRow.size(); row++) {
                    target.requestsByRow.get(row).indexSource().setSourceRow(batch, row);
                }
            }
            if (givenUp == false && everyItemIsARowInOrder(bulkRequest)) {
                bulkRequest.setPreBuiltBatches(batches);
                logger.debug("attached [{}] rows in [{}] batches after ingest", rows, batches.size());
                success = true;
                return true;
            }
            for (Target target : targetsByAbstraction.values()) {
                for (IndexRequest request : target.requestsByRow) {
                    request.indexSource().ensureInlineSource();
                }
            }
            logger.debug("turned [{}] rows back into sources after ingest", rows);
            return false;
        } finally {
            if (success == false) {
                Releasables.close(batches.values());
            }
        }
    }

    /**
     * Whether the bulk is made of the documents that were encoded and nothing else, and the rows of each batch are in the
     * order of the items that hold them. A shard indexes the rows of its batch in their order, which has to be that of the
     * items for two of them for one document to be indexed in the order that the bulk has them in. The rows are in the
     * order in which the documents finished their pipelines, which is another when a document waited on a processor that
     * answers later and the documents after it in the bulk did not.
     */
    private boolean everyItemIsARowInOrder(BulkRequest bulkRequest) {
        if (bulkRequest.requests().size() != rows) {
            // an item that was encoded and failed after, or one that was never encoded
            return false;
        }
        final Map<SourceBatch, Integer> lastRows = new IdentityHashMap<>();
        for (DocWriteRequest<?> request : bulkRequest.requests()) {
            if (request instanceof IndexRequest == false) {
                return false;
            }
            final IndexRequest indexRequest = (IndexRequest) request;
            if (indexRequest.indexSource().hasSourceRow() == false) {
                // such as the document of a failure, which takes the place of the item that failed
                return false;
            }
            final int row = indexRequest.indexSource().rowIndex();
            final Integer lastRow = lastRows.put(indexRequest.indexSource().sourceBatch(), row);
            if (lastRow != null && row < lastRow) {
                logger.debug("documents for [{}] finished their pipelines out of order", indexRequest.index());
                return false;
            }
        }
        return true;
    }

    @Override
    public synchronized void close() {
        if (closed == false) {
            closed = true;
            Releasables.close(targetsByAbstraction.values());
        }
    }
}
