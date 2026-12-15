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

import org.gbif.common.messaging.AbstractMessageCallback;
import org.gbif.common.messaging.api.messages.DirectoryChangedMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the {@link DirectoryUpdater} when the Directory notifies a change. Exceptions are
 * propagated so the message is rejected; the scheduled full synchronization acts as a safety net.
 */
public class DirectoryChangedCallback extends AbstractMessageCallback<DirectoryChangedMessage> {

  private static final Logger LOG = LoggerFactory.getLogger(DirectoryChangedCallback.class);

  private final DirectoryUpdater directoryUpdater;

  public DirectoryChangedCallback(DirectoryUpdater directoryUpdater) {
    this.directoryUpdater = directoryUpdater;
  }

  @Override
  public void handleMessage(DirectoryChangedMessage message) {
    LOG.info("Received {}", message);
    if (message.isFullSync()) {
      directoryUpdater.applyUpdates();
    } else if (message.getParticipantId() != null) {
      directoryUpdater.applyUpdatesForParticipant(message.getParticipantId());
    } else {
      directoryUpdater.applyUpdatesForDirectoryNode(message.getNodeId());
    }
  }
}
