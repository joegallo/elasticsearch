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
import org.elasticsearch.cluster.metadata.IndexAbstraction;
import org.elasticsearch.cluster.metadata.IndexMetadata;
import org.elasticsearch.cluster.metadata.IndexNameExpressionResolver;
import org.elasticsearch.cluster.metadata.ProjectMetadata;
import org.elasticsearch.cluster.routing.IndexRouting;
import org.elasticsearch.common.recycler.Recycler;
import org.elasticsearch.core.Nullable;
import org.elasticsearch.core.Releasable;
import org.elasticsearch.core.Releasables;
import org.elasticsearch.escf.EscfBatch;
import org.elasticsearch.escf.EscfEncoder;
import org.elasticsearch.index.Index;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.ingest.IngestService;
import org.elasticsearch.ingest.IngestedSourceWriter;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;
import org.elasticsearch.sourcebatch.SourceBatch;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SPIKE. Encodes the documents of a bulk into ESCF batches as their ingest pipelines finish, straight from the maps that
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
 * <p>Documents finish their pipelines on any thread, so everything here takes the one lock of the writer.
 */
final class IngestBatchSourceWriter implements IngestedSourceWriter, Releasable {

    private static final Logger logger = LogManager.getLogger(IngestBatchSourceWriter.class);

    /** The batch being built for an index abstraction, and the request of each of its rows. */
    private static final class Target {
        final String abstractionName;
        final EscfEncoder encoder;
        final List<IndexRequest> requestsByRow = new ArrayList<>();

        Target(String abstractionName, EscfEncoder encoder) {
            this.abstractionName = abstractionName;
            this.encoder = encoder;
        }
    }

    private final ProjectMetadata project;
    private final long nowMillis;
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
    private boolean closed;

    private IngestBatchSourceWriter(ProjectMetadata project, long nowMillis, Recycler<BytesRef> recycler, boolean floatArrayColumns) {
        this.project = project;
        this.nowMillis = nowMillis;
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
        long nowMillis,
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
        return new IngestBatchSourceWriter(project, nowMillis, recycler, floatArrayColumns);
    }

    @Override
    public synchronized void write(IndexRequest request, Map<String, Object> source) {
        final Target target = givenUp || closed ? null : target(request.index());
        if (target == null) {
            if (givenUp == false) {
                logger.debug("document for [{}] does not take a batch, serializing the rest of the bulk", request.index());
                givenUp = true;
            }
            SERIALIZE.write(request, source);
            return;
        }
        try {
            target.encoder.parseToScratch(source);
        } catch (IOException e) {
            // only from serializing a map that the encoder does not walk, which is what serializing it here would throw
            throw new ElasticsearchGenerationException("Failed to generate [" + source + "]", e);
        }
        target.encoder.commitScratchTo(0);
        // The request keeps the source that it came with until attach, so it reports no growth for now.
        target.requestsByRow.add(request);
        rows++;
    }

    /** The target that documents for {@code indexName} are encoded for, or {@code null} if they cannot be rows of a batch. */
    @Nullable
    private Target target(String indexName) {
        return targetsByIndexName.computeIfAbsent(indexName, name -> Optional.ofNullable(resolveTarget(name))).orElse(null);
    }

    @Nullable
    private Target resolveTarget(String indexName) {
        final IndexAbstraction abstraction = project.getIndicesLookup()
            .get(IndexNameExpressionResolver.resolveDateMathExpression(indexName, nowMillis));
        if (abstraction == null) {
            // not created yet, which the bulk action does only after ingest
            return null;
        }
        final Index writeIndex = abstraction.getWriteIndex();
        final IndexMetadata indexMetadata = writeIndex == null ? null : project.index(writeIndex);
        if (indexMetadata == null || IndexSettings.isBatchIndexingEnabled(indexMetadata.getSettings()) == false) {
            return null;
        }
        final IndexRouting routing = IndexRouting.fromIndexMetadata(indexMetadata);
        if (routing instanceof IndexRouting.ExtractFromSource
            && routing instanceof IndexRouting.ExtractFromSource.ForIndexDimensions == false) {
            // routed by fields of the source, which a row is not read for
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
            abstraction.getName(),
            // Not the direct walk of JSON, whose parser belongs to the thread that creates the encoder: a map that is not
            // walked is serialized and parsed on whichever thread finishes the document.
            new EscfEncoder(recycler, false, BulkBatchEncoders.floatElementPaths(indexMetadata), floatArrayColumns)
        );
        targetsByAbstraction.put(abstraction.getName(), target);
        targetsByWriteIndex.put(writeIndex, target);
        return target;
    }

    /**
     * Gives the rows that were encoded to {@code bulkRequest}, which is what is left of the bulk after ingest: as pre-built
     * batches if every item of it is a row, and else as the source of each of their items again. To be called once, when
     * every document is through its pipelines.
     *
     * @return whether the bulk now holds batches, which it owns
     */
    synchronized boolean attach(BulkRequest bulkRequest) throws IOException {
        if (rows == 0 || closed) {
            return false;
        }
        final Map<String, SourceBatch> batches = new HashMap<>();
        boolean success = false;
        try {
            for (Target target : targetsByAbstraction.values()) {
                if (target.requestsByRow.isEmpty()) {
                    continue;
                }
                final EscfBatch batch = target.encoder.buildPartition(0);
                batches.put(target.abstractionName, batch);
                assert batch.docCount() == target.requestsByRow.size();
                for (int row = 0; row < target.requestsByRow.size(); row++) {
                    target.requestsByRow.get(row).indexSource().setSourceRow(batch, row);
                }
            }
            if (givenUp == false && everyItemIsARow(bulkRequest)) {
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

    /** Whether the bulk is made of the documents that were encoded and nothing else. */
    private boolean everyItemIsARow(BulkRequest bulkRequest) {
        if (bulkRequest.requests().size() != rows) {
            // an item that was encoded and failed after, or one that was never encoded
            return false;
        }
        for (DocWriteRequest<?> request : bulkRequest.requests()) {
            if ((request instanceof IndexRequest indexRequest && indexRequest.indexSource().hasSourceRow()) == false) {
                // such as the document of a failure, which takes the place of the item that failed
                return false;
            }
        }
        return true;
    }

    @Override
    public synchronized void close() {
        if (closed == false) {
            closed = true;
            for (Target target : targetsByAbstraction.values()) {
                target.encoder.close();
            }
        }
    }
}
