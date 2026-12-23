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
package org.gbif.registry.search.dataset.service;

import org.gbif.api.model.registry.search.DatasetSearchParameter;
import org.gbif.api.model.registry.search.DatasetSearchRequest;
import org.gbif.api.vocabulary.Country;
import org.gbif.registry.search.dataset.DatasetEsFieldMapper;
import org.gbif.registry.search.dataset.DatasetEsResponseParser;
import org.gbif.registry.search.dataset.common.EsSearchRequestBuilder;

import java.util.List;

import org.junit.jupiter.api.Test;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.SearchRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests the requests built for the dataset search export and the sort tiebreaker, without ES. */
class DatasetSearchExportTest {

  private static final String INDEX = "dataset";

  private final EsSearchRequestBuilder<DatasetSearchParameter> requestBuilder =
      new EsSearchRequestBuilder<>(new DatasetEsFieldMapper());

  @Test
  void pageRequestUsesThePointInTimeInsteadOfTheIndex() {
    SearchRequest template = template(new DatasetSearchRequest(0, 2));
    SearchRequest page = newExport(template).pageRequest("pit-1", null);

    assertNotNull(page.pit());
    assertEquals("pit-1", page.pit().id());
    assertEquals(DatasetSearchExport.PIT_KEEP_ALIVE.time(), page.pit().keepAlive().time());
    // a request on a point in time must not name the index
    assertTrue(page.index().isEmpty());
  }

  @Test
  void pageRequestPagesWithSearchAfterNotOffset() {
    SearchRequest template = template(new DatasetSearchRequest(0, 2));
    DatasetSearchExport export = newExport(template);

    SearchRequest firstPage = export.pageRequest("pit-1", null);
    assertNull(firstPage.from());
    assertTrue(firstPage.searchAfter().isEmpty());
    assertEquals(2, firstPage.size());

    List<FieldValue> lastSortValues =
        List.of(FieldValue.of(3), FieldValue.of(1700000000000L), FieldValue.of("a-key"));
    SearchRequest nextPage = export.pageRequest("pit-2", lastSortValues);
    assertNull(nextPage.from());
    assertEquals("pit-2", nextPage.pit().id());
    assertEquals(lastSortValues, nextPage.searchAfter());
  }

  @Test
  void pageRequestKeepsQueryAndSortButDropsFacetsHighlightingAndTotalCount() {
    DatasetSearchRequest request = new DatasetSearchRequest(0, 2);
    request.setQ("birds");
    request.setHighlight(true);
    request.addFacets(DatasetSearchParameter.TYPE);
    request.addPublishingCountryFilter(Country.DENMARK);
    SearchRequest template = template(request);

    SearchRequest page = newExport(template).pageRequest("pit-1", null);

    assertEquals(template.query().toString(), page.query().toString());
    assertEquals(template.sort().toString(), page.sort().toString());
    assertTrue(page.aggregations().isEmpty());
    assertNull(page.highlight());
    assertFalse(page.trackTotalHits().enabled());
  }

  @Test
  void exportCanOnlyBeIteratedOnce() {
    DatasetSearchExport export = newExport(template(new DatasetSearchRequest(0, 2)));
    export.iterator();
    assertThrows(IllegalStateException.class, export::iterator);
  }

  @Test
  void closeWithoutIteratingDoesNotCallElasticsearch() {
    // the client is null: close() must not use it when no point in time was opened
    newExport(template(new DatasetSearchRequest(0, 2))).close();
  }

  @Test
  void searchSortEndsWithKeyTiebreaker() {
    List<SortOptions> sort = template(new DatasetSearchRequest(0, 2)).sort();
    assertTrue(sort.get(0).isField());
    assertEquals("dataScore", sort.get(0).field().field());
    assertKeyTiebreaker(sort.get(sort.size() - 1));
  }

  @Test
  void fullTextSearchSortIsScoreThenKeyTiebreaker() {
    DatasetSearchRequest request = new DatasetSearchRequest(0, 2);
    request.setQ("birds");
    List<SortOptions> sort = template(request).sort();

    assertEquals(2, sort.size());
    assertTrue(sort.get(0).isScore());
    assertEquals(SortOrder.Desc, sort.get(0).score().order());
    assertKeyTiebreaker(sort.get(1));
  }

  private static void assertKeyTiebreaker(SortOptions sortOptions) {
    assertTrue(sortOptions.isField());
    assertEquals("key", sortOptions.field().field());
    assertEquals(SortOrder.Asc, sortOptions.field().order());
  }

  private SearchRequest template(DatasetSearchRequest request) {
    return requestBuilder.buildSearchRequest(request, true, INDEX);
  }

  private static DatasetSearchExport newExport(SearchRequest template) {
    // the client is never used by these tests
    return new DatasetSearchExport(null, INDEX, template, DatasetEsResponseParser.create());
  }
}
