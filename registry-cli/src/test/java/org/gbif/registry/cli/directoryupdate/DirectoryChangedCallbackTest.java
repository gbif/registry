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
package org.gbif.registry.cli.directoryupdate;

import org.gbif.common.messaging.api.messages.DirectoryChangedMessage;
import org.gbif.ws.json.JacksonJsonObjectMapperProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

@ExtendWith(MockitoExtension.class)
public class DirectoryChangedCallbackTest {

  private static final ObjectMapper MAPPER = JacksonJsonObjectMapperProvider.getObjectMapper();

  @Mock private DirectoryUpdater updater;

  @Test
  public void testFullSync() throws Exception {
    DirectoryChangedMessage message = MAPPER.readValue("{}", DirectoryChangedMessage.class);
    assertTrue(message.isFullSync());

    new DirectoryChangedCallback(updater).handleMessage(message);

    verify(updater).applyUpdates();
    verifyNoMoreInteractions(updater);
  }

  @Test
  public void testParticipantWinsOverNode() throws Exception {
    DirectoryChangedMessage message =
        MAPPER.readValue(
            "{\"participantId\": 12, \"nodeId\": 3, \"changeType\": \"UPDATED\"}",
            DirectoryChangedMessage.class);

    new DirectoryChangedCallback(updater).handleMessage(message);

    verify(updater).applyUpdatesForParticipant(12);
    verifyNoMoreInteractions(updater);
  }

  @Test
  public void testNodeOnly() throws Exception {
    DirectoryChangedMessage message =
        MAPPER.readValue("{\"nodeId\": 3}", DirectoryChangedMessage.class);

    new DirectoryChangedCallback(updater).handleMessage(message);

    verify(updater).applyUpdatesForDirectoryNode(3);
    verifyNoMoreInteractions(updater);
  }

  @Test
  public void testRoundTrip() throws Exception {
    DirectoryChangedMessage message = new DirectoryChangedMessage(12, null);
    assertEquals(
        message,
        MAPPER.readValue(MAPPER.writeValueAsString(message), DirectoryChangedMessage.class));
  }
}
