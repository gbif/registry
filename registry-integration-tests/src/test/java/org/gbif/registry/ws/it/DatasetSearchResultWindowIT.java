/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.gbif.registry.ws.it;

import org.gbif.api.model.common.search.SearchResponse;
import org.gbif.api.model.registry.Dataset;
import org.gbif.api.model.registry.Installation;
import org.gbif.api.model.registry.Organization;
import org.gbif.api.model.registry.search.DatasetSearchParameter;
import org.gbif.api.model.registry.search.DatasetSearchRequest;
import org.gbif.api.model.registry.search.DatasetSearchResult;
import org.gbif.api.service.registry.DatasetSearchService;
import org.gbif.api.service.registry.DatasetService;
import org.gbif.api.service.registry.InstallationService;
import org.gbif.api.service.registry.NodeService;
import org.gbif.api.service.registry.OrganizationService;
import org.gbif.registry.search.dataset.indexing.DatasetRealtimeIndexer;
import org.gbif.registry.search.dataset.service.AsyncDatasetSearchService;
import org.gbif.registry.search.dataset.service.DatasetSearchExport;
import org.gbif.registry.search.dataset.service.DatasetSearchExportService;
import org.gbif.registry.search.test.DatasetSearchUpdateUtils;
import org.gbif.registry.search.test.ElasticsearchTestContainerConfiguration;
import org.gbif.registry.test.TestDataFactory;
import org.gbif.ws.client.filter.SimplePrincipalProvider;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.web.server.LocalServerPort;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import jakarta.annotation.Nullable;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests paging limits of the dataset search: requests beyond the index max_result_window are
 * rejected with a 400, and the export pages with a point in time and search_after, so it is not
 * limited by that window.
 *
 * <p>The default max_result_window (10000) is used for the search checks, and the export is tested
 * on an index whose max_result_window is lowered, instead of indexing thousands of datasets.
 */
public class DatasetSearchResultWindowIT extends BaseItTest {

  // ES and registry default: elasticsearch.registry.maxResultWindow is not set in the tests
  private static final int MAX_RESULT_WINDOW = 10_000;

  private final DatasetSearchService searchService;
  private final AsyncDatasetSearchService asyncSearchService;
  private final DatasetSearchExportService searchExportService;
  private final DatasetService datasetService;
  private final OrganizationService organizationService;
  private final NodeService nodeService;
  private final InstallationService installationService;
  private final DatasetRealtimeIndexer datasetRealtimeIndexer;
  private final TestDataFactory testDataFactory;
  private final ElasticsearchTestContainerConfiguration elasticsearchContainer;
  private final String index;
  private final int localServerPort;
  private final HttpClient httpClient = HttpClient.newHttpClient();

  @Autowired
  public DatasetSearchResultWindowIT(
      DatasetSearchService searchService,
      AsyncDatasetSearchService asyncSearchService,
      DatasetSearchExportService searchExportService,
      DatasetService datasetService,
      OrganizationService organizationService,
      NodeService nodeService,
      InstallationService installationService,
      DatasetRealtimeIndexer datasetRealtimeIndexer,
      TestDataFactory testDataFactory,
      @Nullable SimplePrincipalProvider simplePrincipalProvider,
      ElasticsearchTestContainerConfiguration elasticsearchTestContainer,
      @Value("${elasticsearch.registry.index}") String index,
      @LocalServerPort int localServerPort) {
    super(simplePrincipalProvider, elasticsearchTestContainer);
    this.searchService = searchService;
    this.asyncSearchService = asyncSearchService;
    this.searchExportService = searchExportService;
    this.datasetService = datasetService;
    this.organizationService = organizationService;
    this.nodeService = nodeService;
    this.installationService = installationService;
    this.datasetRealtimeIndexer = datasetRealtimeIndexer;
    this.testDataFactory = testDataFactory;
    this.elasticsearchContainer = elasticsearchTestContainer;
    this.index = index;
    this.localServerPort = localServerPort;
  }

  @BeforeEach
  public void resetIndex() throws IOException {
    // also resets index settings changed by a test, such as max_result_window
    elasticsearchContainer.recreateIndex();
  }

  @Test
  public void testSearchBeyondResultWindowIsRejected() {
    // offset + limit equal to the window is accepted
    assertDoesNotThrow(
        () -> searchService.search(new DatasetSearchRequest(MAX_RESULT_WINDOW - 1, 1)));

    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> searchService.search(new DatasetSearchRequest(MAX_RESULT_WINDOW, 1)));
    assertTrue(ex.getMessage().contains("Max offset exceeded"));
  }

  @Test
  public void testAsyncSearchBeyondResultWindowIsRejected() {
    CompletableFuture<SearchResponse<DatasetSearchResult, DatasetSearchParameter>> future =
        asyncSearchService.searchAsync(new DatasetSearchRequest(MAX_RESULT_WINDOW, 1));

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS));
    assertTrue(
        hasCause(ex, IllegalArgumentException.class),
        "The search must fail with an IllegalArgumentException, was: " + ex);
  }

  @Test
  public void testSearchEndpointReturns400BeyondResultWindow() throws Exception {
    HttpResponse<String> ok = get("/dataset/search?offset=0&limit=1");
    assertEquals(200, ok.statusCode());

    HttpResponse<String> rejected =
        get("/dataset/search?offset=" + MAX_RESULT_WINDOW + "&limit=1");
    assertEquals(400, rejected.statusCode());
    assertTrue(
        rejected.body().contains("Max offset exceeded"),
        "Unexpected response body: " + rejected.body());
  }

  @Test
  public void testExportReturnsAllDatasetsAcrossPages() {
    UUID organizationKey = createOrganization();
    List<UUID> keys = createDatasets(organizationKey, 5);
    // datasets of another publisher must not be exported
    createDatasets(createOrganization(), 2);
    DatasetSearchUpdateUtils.awaitUpdates(datasetRealtimeIndexer, elasticsearchContainer);

    DatasetSearchRequest request = byPublisher(organizationKey);
    List<UUID> searchOrder =
        searchService.search(request).getResults().stream()
            .map(DatasetSearchResult::getKey)
            .collect(Collectors.toList());
    assertEquals(new HashSet<>(keys), new HashSet<>(searchOrder));

    // page sizes that end with a partial page, an exactly full page and a single page
    for (int pageSize : new int[] {1, 2, 5, 10}) {
      List<UUID> exported = export(request, pageSize);
      assertEquals(5, exported.size(), "Wrong number of datasets with page size " + pageSize);
      assertEquals(5, new HashSet<>(exported).size(), "Duplicates with page size " + pageSize);
      // the export uses the search sort, which ends with the key tiebreaker
      assertEquals(searchOrder, exported, "Wrong order with page size " + pageSize);
    }
  }

  @Test
  public void testExportIsNotLimitedByMaxResultWindow() throws IOException {
    UUID organizationKey = createOrganization();
    List<UUID> keys = createDatasets(organizationKey, 5);
    DatasetSearchUpdateUtils.awaitUpdates(datasetRealtimeIndexer, elasticsearchContainer);

    setMaxResultWindow(2);

    // offset paging beyond the lowered window now fails in Elasticsearch
    DatasetSearchRequest beyondWindow = byPublisher(organizationKey);
    beyondWindow.setOffset(2);
    beyondWindow.setLimit(1);
    RuntimeException searchFailure =
        assertThrows(RuntimeException.class, () -> searchService.search(beyondWindow));
    assertFalse(
        searchFailure instanceof IllegalArgumentException,
        "The registry check must not be the one rejecting this request");

    // the export pages with search_after, which is not limited by the window
    List<UUID> exported = export(byPublisher(organizationKey), 2);
    assertEquals(new HashSet<>(keys), new HashSet<>(exported));
    assertEquals(keys.size(), exported.size());
  }

  @Test
  public void testExportWithFullTextQuery() {
    UUID organizationKey = createOrganization();
    List<UUID> matching =
        createDatasets(organizationKey, 3, "Pontaurus mountain survey");
    createDatasets(organizationKey, 2, "Coastal birds survey");
    DatasetSearchUpdateUtils.awaitUpdates(datasetRealtimeIndexer, elasticsearchContainer);

    DatasetSearchRequest request = byPublisher(organizationKey);
    request.setQ("Pontaurus");

    List<UUID> exported = export(request, 1);
    assertEquals(new HashSet<>(matching), new HashSet<>(exported));
    assertEquals(matching.size(), exported.size());
  }

  @Test
  public void testExportReleasesPointInTime() throws IOException {
    UUID organizationKey = createOrganization();
    createDatasets(organizationKey, 3);
    DatasetSearchUpdateUtils.awaitUpdates(datasetRealtimeIndexer, elasticsearchContainer);
    long openContextsBefore = openSearchContexts();

    // closed early, after the first page
    try (DatasetSearchExport export =
        searchExportService.export(byPublisher(organizationKey), 1)) {
      Iterator<DatasetSearchResult> it = export.iterator();
      assertTrue(it.hasNext());
      it.next();
      assertTrue(
          openSearchContexts() > openContextsBefore,
          "A point in time must be open while the export is read");
    }
    assertEquals(openContextsBefore, openSearchContexts());

    // read to the end: the point in time is released with the last page, before close()
    try (DatasetSearchExport export =
        searchExportService.export(byPublisher(organizationKey), 2)) {
      export.forEach(result -> {});
      assertEquals(openContextsBefore, openSearchContexts());
    }
  }

  @Test
  public void testExportEndpointReturnsCompleteFile() throws Exception {
    UUID organizationKey = createOrganization();
    List<UUID> keys = createDatasets(organizationKey, 3);
    createDatasets(createOrganization(), 1);
    DatasetSearchUpdateUtils.awaitUpdates(datasetRealtimeIndexer, elasticsearchContainer);

    HttpResponse<String> response =
        get("/dataset/search/export?format=TSV&publishingOrg=" + organizationKey);
    assertEquals(200, response.statusCode());

    List<String> lines =
        Arrays.stream(response.body().split("\\R"))
            .filter(line -> !line.isBlank())
            .collect(Collectors.toList());
    // header + one line per dataset
    assertEquals(keys.size() + 1, lines.size(), "Unexpected export: " + response.body());
    Set<UUID> exportedKeys =
        lines.stream()
            .skip(1)
            .map(line -> UUID.fromString(line.split("\t")[0]))
            .collect(Collectors.toSet());
    assertEquals(new HashSet<>(keys), exportedKeys);
  }

  private List<UUID> export(DatasetSearchRequest request, int pageSize) {
    List<UUID> keys = new ArrayList<>();
    try (DatasetSearchExport export = searchExportService.export(request, pageSize)) {
      export.forEach(result -> keys.add(result.getKey()));
    }
    return keys;
  }

  private static DatasetSearchRequest byPublisher(UUID organizationKey) {
    DatasetSearchRequest request = new DatasetSearchRequest(0, 100);
    request.addParameter(DatasetSearchParameter.PUBLISHING_ORG, organizationKey.toString());
    return request;
  }

  private UUID createOrganization() {
    UUID nodeKey = nodeService.create(testDataFactory.newNode());
    Organization organization = testDataFactory.newOrganization(nodeKey);
    return organizationService.create(organization);
  }

  private List<UUID> createDatasets(UUID organizationKey, int count) {
    return createDatasets(organizationKey, count, null);
  }

  private List<UUID> createDatasets(UUID organizationKey, int count, @Nullable String title) {
    Installation installation = testDataFactory.newInstallation(organizationKey);
    UUID installationKey = installationService.create(installation);

    List<UUID> keys = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      Dataset dataset = testDataFactory.newDataset(organizationKey, installationKey);
      if (title != null) {
        dataset.setTitle(title + " " + i);
      }
      keys.add(datasetService.create(dataset));
    }
    return keys;
  }

  private void setMaxResultWindow(int maxResultWindow) throws IOException {
    ElasticsearchClient client = elasticsearchContainer.getElasticsearchClient();
    client
        .indices()
        .putSettings(p -> p.index(index).settings(s -> s.maxResultWindow(maxResultWindow)));
  }

  /** Open search contexts of the index; an open point in time holds one per shard. */
  private long openSearchContexts() throws IOException {
    ElasticsearchClient client = elasticsearchContainer.getElasticsearchClient();
    Long openContexts =
        client
            .indices()
            .stats(s -> s.index(index).metric("search"))
            .all()
            .total()
            .search()
            .openContexts();
    return openContexts != null ? openContexts : 0;
  }

  private HttpResponse<String> get(String path) throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + localServerPort + path))
            .GET()
            .build();
    return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static boolean hasCause(Throwable throwable, Class<? extends Throwable> causeClass) {
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      if (causeClass.isInstance(t)) {
        return true;
      }
    }
    return false;
  }
}
