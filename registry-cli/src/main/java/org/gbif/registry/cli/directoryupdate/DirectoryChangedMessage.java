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

import org.gbif.common.messaging.api.Message;

import java.util.Objects;
import java.util.StringJoiner;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.annotation.Nullable;

/**
 * Message published by the GBIF Directory when a Participant or Node has changed and the change
 * must be propagated to the Registry.
 *
 * <p>JSON contract (all fields optional):
 *
 * <pre>
 * {"participantId": 123}   sync the Registry Node of that participant
 * {"nodeId": 456}          sync the Registry Node of the participant owning that Directory node
 * {}                       full synchronization
 * </pre>
 *
 * If both are present, {@code participantId} wins. Unknown fields are ignored so the Directory can
 * add information (e.g. the type of change) without breaking this consumer.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class DirectoryChangedMessage implements Message {

  public static final String ROUTING_KEY = "directory.changed";

  private final Integer participantId;
  private final Integer nodeId;

  @JsonCreator
  public DirectoryChangedMessage(
      @JsonProperty("participantId") @Nullable Integer participantId,
      @JsonProperty("nodeId") @Nullable Integer nodeId) {
    this.participantId = participantId;
    this.nodeId = nodeId;
  }

  @Nullable
  public Integer getParticipantId() {
    return participantId;
  }

  @Nullable
  public Integer getNodeId() {
    return nodeId;
  }

  /** @return true if the message does not target a specific participant or node */
  @JsonIgnore
  public boolean isFullSync() {
    return participantId == null && nodeId == null;
  }

  @JsonIgnore
  @Override
  public String getRoutingKey() {
    return ROUTING_KEY;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    DirectoryChangedMessage that = (DirectoryChangedMessage) o;
    return Objects.equals(participantId, that.participantId) && Objects.equals(nodeId, that.nodeId);
  }

  @Override
  public int hashCode() {
    return Objects.hash(participantId, nodeId);
  }

  @Override
  public String toString() {
    return new StringJoiner(", ", DirectoryChangedMessage.class.getSimpleName() + "[", "]")
        .add("participantId=" + participantId)
        .add("nodeId=" + nodeId)
        .toString();
  }
}
