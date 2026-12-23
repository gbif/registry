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

import org.gbif.api.model.registry.search.DatasetSearchRequest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests the max result window check of the dataset search, which needs no Elasticsearch. */
class DatasetSearchServiceEsResultWindowTest {

  private static final int MAX_RESULT_WINDOW = 100;

  private final DatasetSearchServiceEs service =
      new DatasetSearchServiceEs("dataset", MAX_RESULT_WINDOW, null, null);

  @Test
  void acceptsRequestsWithinTheWindow() {
    assertDoesNotThrow(() -> service.checkResultWindow(new DatasetSearchRequest(0, 20)));
    assertDoesNotThrow(() -> service.checkResultWindow(new DatasetSearchRequest(80, 20)));
    // offset + limit equal to the window is still accepted by Elasticsearch
    assertDoesNotThrow(() -> service.checkResultWindow(new DatasetSearchRequest(99, 1)));
    assertDoesNotThrow(() -> service.checkResultWindow(new DatasetSearchRequest(0, 100)));
  }

  @Test
  void rejectsRequestsBeyondTheWindow() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> service.checkResultWindow(new DatasetSearchRequest(100, 1)));
    assertTrue(ex.getMessage().contains("Max offset exceeded"));
    assertTrue(ex.getMessage().contains("100 + 1"));
    assertTrue(ex.getMessage().contains("/v1/dataset"));

    assertThrows(
        IllegalArgumentException.class,
        () -> service.checkResultWindow(new DatasetSearchRequest(90, 20)));
    assertThrows(
        IllegalArgumentException.class,
        () -> service.checkResultWindow(new DatasetSearchRequest(0, 101)));
  }

  @Test
  void rejectsOffsetsThatWouldOverflow() {
    assertThrows(
        IllegalArgumentException.class,
        () -> service.checkResultWindow(new DatasetSearchRequest(Long.MAX_VALUE, 20)));
  }

  @Test
  void searchRejectsRequestsBeyondTheWindowBeforeCallingElasticsearch() {
    // no Elasticsearch client: the request must be rejected before it is needed
    assertThrows(
        IllegalArgumentException.class, () -> service.search(new DatasetSearchRequest(100, 20)));
  }
}
