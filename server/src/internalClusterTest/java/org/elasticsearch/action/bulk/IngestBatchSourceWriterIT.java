/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.action.bulk;

import org.apache.logging.log4j.Level;
import org.elasticsearch.Build;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.support.WriteRequest;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.util.CollectionUtils;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.ingest.AbstractProcessor;
import org.elasticsearch.ingest.IngestDocument;
import org.elasticsearch.ingest.Processor;
import org.elasticsearch.plugins.IngestPlugin;
import org.elasticsearch.plugins.Plugin;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.test.ESIntegTestCase;
import org.elasticsearch.test.MockLog;
import org.elasticsearch.test.junit.annotations.TestLogging;
import org.junit.ClassRule;
import org.junit.rules.TestRule;
import org.junit.runners.model.Statement;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertAcked;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertHitCount;
import static org.elasticsearch.test.hamcrest.ElasticsearchAssertions.assertResponse;

/**
 * SPIKE. Bulks whose documents all run an ingest pipeline are encoded into batches from the maps that the pipelines leave,
 * and reach the shards as batches, or as sources when a document ends up where a batch cannot go.
 */
@TestLogging(value = "org.elasticsearch.action.bulk.IngestBatchSourceWriter:DEBUG", reason = "tells which form the bulk took")
@ESIntegTestCase.ClusterScope(scope = ESIntegTestCase.Scope.SUITE, numDataNodes = 2)
public class IngestBatchSourceWriterIT extends ESIntegTestCase {

    @ClassRule
    public static TestRule snapshotBuildRule = (base, description) -> new Statement() {
        @Override
        public void evaluate() throws Throwable {
            assumeTrue("batch indexing requires snapshot builds", Build.current().isSnapshot());
            base.evaluate();
        }
    };

    /** A processor that leaves what processors leave: a string, a {@code Float} and a {@code ZonedDateTime}; it may reroute. */
    public static class EnrichingPlugin extends Plugin implements IngestPlugin {
        @Override
        public Map<String, Processor.Factory> getProcessors(Processor.Parameters parameters) {
            return Map.of("enriching", (factories, tag, description, config, projectId) -> {
                final String oddTo = (String) config.remove("reroute_odd_to");
                return new AbstractProcessor(tag, description) {
                    @Override
                    public IngestDocument execute(IngestDocument document) {
                        final int value = document.getFieldValue("value", Integer.class);
                        document.setFieldValue("added", "doc-" + value);
                        document.setFieldValue("ratio", value / 4f);
                        document.setFieldValue("ingested", ZonedDateTime.of(2026, 12, 3, 1, 2, 3, 0, ZoneOffset.UTC));
                        if (oddTo != null && value % 2 == 1) {
                            document.setFieldValue("_index", oddTo);
                        }
                        return document;
                    }

                    @Override
                    public String getType() {
                        return "enriching";
                    }
                };
            });
        }
    }

    @Override
    protected Collection<Class<? extends Plugin>> nodePlugins() {
        return CollectionUtils.appendToCopy(super.nodePlugins(), EnrichingPlugin.class);
    }

    @Override
    protected Settings nodeSettings(int nodeOrdinal, Settings otherSettings) {
        return Settings.builder()
            .put(super.nodeSettings(nodeOrdinal, otherSettings))
            .put(BatchIndexingEnabled.BATCH_INDEXING.getKey(), true)
            .build();
    }

    private void createIndex(String index, boolean batchIndexing) {
        assertAcked(
            indicesAdmin().prepareCreate(index)
                .setSettings(
                    Settings.builder()
                        .put("index.number_of_shards", 2)
                        .put("index.number_of_replicas", 1)
                        .put("index.mapping.source.mode", "synthetic")
                        .put(IndexSettings.BATCH_INDEXING.getKey(), batchIndexing)
                )
                .setMapping(
                    "name",
                    "type=keyword",
                    "value",
                    "type=long",
                    "added",
                    "type=keyword",
                    "ratio",
                    "type=float",
                    "ingested",
                    "type=date"
                )
        );
        ensureGreen(index);
    }

    private static BulkRequest bulk(String index, String pipeline, int docs) {
        BulkRequest bulk = new BulkRequest().setRefreshPolicy(WriteRequest.RefreshPolicy.IMMEDIATE);
        for (int i = 0; i < docs; i++) {
            bulk.add(new IndexRequest(index).id("doc-" + i).setPipeline(pipeline).source(Map.of("name", "n" + i, "value", i)));
        }
        return bulk;
    }

    private void assertDocs(String index, List<Integer> values) {
        assertResponse(prepareSearch(index).setSize(1000), response -> {
            assertHitCount(response, values.size());
            Map<Integer, Map<String, Object>> byValue = new HashMap<>();
            for (SearchHit hit : response.getHits()) {
                Map<String, Object> source = hit.getSourceAsMap();
                byValue.put(((Number) source.get("value")).intValue(), source);
            }
            for (int value : values) {
                Map<String, Object> source = byValue.get(value);
                assertNotNull("doc " + value, source);
                assertEquals("n" + value, source.get("name"));
                assertEquals("doc-" + value, source.get("added"));
                assertEquals(value / 4d, ((Number) source.get("ratio")).doubleValue(), 0d);
                assertEquals("2026-12-03T01:02:03.000Z", source.get("ingested"));
            }
        });
    }

    private void bulkExpecting(BulkRequest bulk, String message) {
        MockLog.assertThatLogger(() -> {
            BulkResponse response = client().bulk(bulk).actionGet();
            assertFalse(response.buildFailureMessage(), response.hasFailures());
        },
            IngestBatchSourceWriter.class,
            new MockLog.SeenEventExpectation("form of the bulk", IngestBatchSourceWriter.class.getName(), Level.DEBUG, message)
        );
    }

    public void testBulkThroughAPipelineIsEncodedFromItsMaps() {
        createIndex("batched", true);
        putJsonPipeline("enrich", "{\"processors\": [{\"enriching\": {}}]}");
        bulkExpecting(bulk("batched", "enrich", 50), "attached [50] rows in [1] batches after ingest");
        assertDocs("batched", java.util.stream.IntStream.range(0, 50).boxed().toList());
    }

    public void testReroutedDocumentsGetABatchOfTheirOwn() {
        createIndex("even", true);
        createIndex("odd", true);
        putJsonPipeline("split", "{\"processors\": [{\"enriching\": {\"reroute_odd_to\": \"odd\"}}]}");
        bulkExpecting(bulk("even", "split", 50), "attached [50] rows in [2] batches after ingest");
        assertDocs("even", java.util.stream.IntStream.range(0, 50).filter(i -> i % 2 == 0).boxed().toList());
        assertDocs("odd", java.util.stream.IntStream.range(0, 50).filter(i -> i % 2 == 1).boxed().toList());
    }

    public void testDocumentReroutedToAnIndexWithoutBatchesTurnsRowsBackIntoSources() {
        createIndex("with-batches", true);
        createIndex("without-batches", false);
        putJsonPipeline("split-out", "{\"processors\": [{\"enriching\": {\"reroute_odd_to\": \"without-batches\"}}]}");
        bulkExpecting(bulk("with-batches", "split-out", 50), "turned [1] rows back into sources after ingest");
        assertDocs("with-batches", java.util.stream.IntStream.range(0, 50).filter(i -> i % 2 == 0).boxed().toList());
        assertDocs("without-batches", java.util.stream.IntStream.range(0, 50).filter(i -> i % 2 == 1).boxed().toList());
    }

    public void testBulkWithADocumentWithoutAPipelineIsSerialized() {
        createIndex("mixed", true);
        putJsonPipeline("enrich-mixed", "{\"processors\": [{\"enriching\": {}}]}");
        BulkRequest bulk = bulk("mixed", "enrich-mixed", 10);
        bulk.add(
            new IndexRequest("mixed").id("plain")
                .source(Map.of("name", "n100", "value", 100, "added", "doc-100", "ratio", 25f, "ingested", "2026-12-03T01:02:03.000Z"))
        );
        BulkResponse response = client().bulk(bulk).actionGet();
        assertFalse(response.buildFailureMessage(), response.hasFailures());
        List<Integer> values = new java.util.ArrayList<>(java.util.stream.IntStream.range(0, 10).boxed().toList());
        values.add(100);
        assertDocs("mixed", values);
    }
}
