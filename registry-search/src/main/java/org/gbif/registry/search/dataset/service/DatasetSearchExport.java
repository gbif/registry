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

import org.gbif.api.model.registry.search.DatasetSearchResult;
import org.gbif.registry.search.dataset.DatasetEsResponseParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import com.fasterxml.jackson.databind.node.ObjectNode;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import lombok.extern.slf4j.Slf4j;

/**
 * Iterates over all results of a dataset search, page by page, with a point in time (PIT) and
 * search_after. Unlike offset paging, it is not limited by the index max_result_window and the
 * results come from one consistent view of the index.
 *
 * <p>It can be iterated once and must be closed to release the point in time; the point in time
 * is also released when the last page is read, and otherwise expires after its keep-alive.
 */
@Slf4j
public class DatasetSearchExport implements Iterable<DatasetSearchResult>, AutoCloseable {

  /** How long the point in time is kept between two page requests. */
  static final Time PIT_KEEP_ALIVE = Time.of(t -> t.time("2m"));

  private final ElasticsearchClient elasticsearchClient;
  private final String index;
  private final SearchRequest template;
  private final DatasetEsResponseParser esResponseParser;

  private String pitId;
  private boolean iterated;

  /**
   * @param template search request whose query, post filter, sort, source filter and size are used
   *     for every page; its sort must end with a unique field
   */
  DatasetSearchExport(
      ElasticsearchClient elasticsearchClient,
      String index,
      SearchRequest template,
      DatasetEsResponseParser esResponseParser) {
    this.elasticsearchClient = elasticsearchClient;
    this.index = index;
    this.template = template;
    this.esResponseParser = esResponseParser;
  }

  @Override
  public Iterator<DatasetSearchResult> iterator() {
    if (iterated) {
      throw new IllegalStateException("A dataset search export can only be iterated once");
    }
    iterated = true;
    return new PageIterator();
  }

  @Override
  public void close() {
    closePit();
  }

  private String openPit() throws IOException {
    return elasticsearchClient
        .openPointInTime(o -> o.index(index).keepAlive(PIT_KEEP_ALIVE))
        .id();
  }

  private void closePit() {
    if (pitId == null) {
      return;
    }
    String id = pitId;
    pitId = null;
    try {
      elasticsearchClient.closePointInTime(c -> c.id(id));
    } catch (Exception ex) {
      // not fatal: an unclosed point in time expires after its keep-alive
      log.warn("Could not close the point in time of a dataset search export", ex);
    }
  }

  /** Builds the request of one page: same query and sort as the template, on the point in time. */
  SearchRequest pageRequest(String pitId, List<FieldValue> searchAfter) {
    SearchRequest.Builder builder =
        new SearchRequest.Builder()
            .pit(p -> p.id(pitId).keepAlive(PIT_KEEP_ALIVE))
            .size(template.size())
            .trackTotalHits(t -> t.enabled(false));
    if (template.query() != null) {
      builder.query(template.query());
    }
    if (template.postFilter() != null) {
      builder.postFilter(template.postFilter());
    }
    if (template.source() != null) {
      builder.source(template.source());
    }
    if (template.sort() != null && !template.sort().isEmpty()) {
      builder.sort(template.sort());
    }
    if (searchAfter != null && !searchAfter.isEmpty()) {
      builder.searchAfter(searchAfter);
    }
    return builder.build();
  }

  private class PageIterator implements Iterator<DatasetSearchResult> {

    private Iterator<DatasetSearchResult> page = Collections.emptyIterator();
    private List<FieldValue> searchAfter;
    private boolean lastPage;

    @Override
    public boolean hasNext() {
      while (!page.hasNext() && !lastPage) {
        fetchNextPage();
      }
      return page.hasNext();
    }

    @Override
    public DatasetSearchResult next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      return page.next();
    }

    private void fetchNextPage() {
      try {
        if (pitId == null) {
          pitId = openPit();
        }
        SearchResponse<ObjectNode> response =
            elasticsearchClient.search(pageRequest(pitId, searchAfter), ObjectNode.class);
        // ES may return a new id for the point in time, which must be used from then on
        if (response.pitId() != null) {
          pitId = response.pitId();
        }

        List<Hit<ObjectNode>> hits = response.hits().hits();
        lastPage = hits.size() < template.size();
        if (!hits.isEmpty()) {
          searchAfter = hits.get(hits.size() - 1).sort();
        }
        page = esResponseParser.buildSearchResults(response).iterator();

        if (lastPage) {
          closePit();
        }
      } catch (IOException ex) {
        throw new UncheckedIOException("Dataset search export failed", ex);
      }
    }
  }
}
