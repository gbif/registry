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

import org.gbif.api.model.common.paging.PagingRequest;
import org.gbif.api.model.common.paging.PagingResponse;
import org.gbif.api.model.directory.Node;
import org.gbif.api.model.directory.Participant;
import org.gbif.api.model.registry.Identifier;
import org.gbif.api.service.directory.NodeService;
import org.gbif.api.service.directory.ParticipantService;
import org.gbif.api.vocabulary.IdentifierType;
import org.gbif.registry.cli.common.DirectoryRegistryMapping;
import org.gbif.registry.persistence.mapper.IdentifierMapper;
import org.gbif.registry.persistence.mapper.NodeMapper;
import org.gbif.registry.persistence.mapper.params.NodeListParams;
import org.gbif.registry.service.WithMyBatis;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.google.common.collect.Sets;

import jakarta.annotation.Nullable;

/**
 * Main logic Only a limited set of fields are updated see {@link #shouldUpdateRegistryNode} and
 * {@link #fillRegistryNode}
 */
@Component
public class DirectoryUpdater {

  private static final Logger LOG = LoggerFactory.getLogger(DirectoryUpdater.class);

  private static final int DEFAULT_MAX_LIMIT = 1000;
  private static final String DIRECTORY_UPDATE_USER = "directory-update-robot";

  private ParticipantService directoryParticipantService;
  private NodeService directoryNodeService;

  private NodeMapper nodeMapper;
  private IdentifierMapper identifierMapper;
  private WithMyBatis withMyBatis;

  public DirectoryUpdater(
      ParticipantService directoryParticipantService,
      NodeService directoryNodeService,
      NodeMapper nodeMapper,
      IdentifierMapper identifierMapper,
      WithMyBatis withMyBatis) {
    this.directoryParticipantService = directoryParticipantService;
    this.directoryNodeService = directoryNodeService;
    this.nodeMapper = nodeMapper;
    this.identifierMapper = identifierMapper;
    this.withMyBatis = withMyBatis;
  }

  /**
   * Apply the updates from the Directory to the Registry (if required) for all participants.
   *
   * <p>Synchronized with the per-participant variants so a scheduled run and a run triggered by a
   * Directory message can't race and create the same Registry Node twice.
   */
  public synchronized void applyUpdates() {
    // get all participant from the Directory
    PagingResponse<Participant> participants =
        directoryParticipantService.list(null, new PagingRequest(0, DEFAULT_MAX_LIMIT));
    PagingResponse<Node> nodes =
        directoryNodeService.list(null, new PagingRequest(0, DEFAULT_MAX_LIMIT));

    Map<Integer, Participant> participantsById = new HashMap<>();
    Map<Integer, Node> nodeByParticipantsId = new HashMap<>();
    for (Participant participant : participants.getResults()) {
      participantsById.put(participant.getId(), participant);
    }

    for (Node node : nodes.getResults()) {
      if (node.getParticipantId() != null) {
        nodeByParticipantsId.merge(node.getParticipantId(), node, DirectoryUpdater::lowestId);
      } else {
        LOG.warn("Directory Node {} without link to a Participant skipped.", node.getId());
      }
    }

    List<org.gbif.api.model.registry.Node> registryNodes =
        nodeMapper.list(
            NodeListParams.builder().page(new PagingRequest(0, DEFAULT_MAX_LIMIT)).build());
    Integer participantId;
    Participant participant;
    Set<Integer> participantFoundInRegistry = new HashSet<>();
    for (org.gbif.api.model.registry.Node registryNode : registryNodes) {
      participantId = findParticipantId(registryNode);
      if (participantId != null) {
        participant = participantsById.get(participantId);
        participantFoundInRegistry.add(participantId);
        if (participant != null) {
          syncRegistryNode(registryNode, participant, nodeByParticipantsId.get(participantId));
        } else {
          flagMissingFromDirectory(registryNode, participantId);
        }
      }
    }

    // create Node in the Registry if present in the Directory
    // copy keys (participantId)
    for (Integer remainingParticipantId :
        Sets.difference(participantsById.keySet(), participantFoundInRegistry)) {
      createRegistryNode(
          participantsById.get(remainingParticipantId),
          nodeByParticipantsId.get(remainingParticipantId));
    }
  }

  /**
   * Apply the updates from the Directory to the Registry (if required) for a single participant.
   * Creates the Registry Node if the participant has none yet. If the participant no longer exists
   * in the Directory, the linked Registry Node(s) are flagged (logged) but never deleted.
   */
  public synchronized void applyUpdatesForParticipant(int participantId) {
    Participant participant = directoryParticipantService.get(participantId);
    List<org.gbif.api.model.registry.Node> registryNodes = findRegistryNodes(participantId);

    if (participant == null) {
      if (registryNodes.isEmpty()) {
        LOG.warn("Participant {} not found in the Directory nor in the Registry", participantId);
      }
      registryNodes.forEach(n -> flagMissingFromDirectory(n, participantId));
      return;
    }

    Node directoryNode = findDirectoryNode(participant);
    if (registryNodes.isEmpty()) {
      createRegistryNode(participant, directoryNode);
    } else {
      registryNodes.forEach(n -> syncRegistryNode(n, participant, directoryNode));
    }
  }

  /**
   * Apply the updates from the Directory to the Registry (if required) for the participant that
   * owns the given Directory Node. If the node was deleted or detached from its participant, the
   * previous participant is unknown so a full synchronization is run instead.
   */
  public void applyUpdatesForDirectoryNode(int directoryNodeId) {
    Node directoryNode = directoryNodeService.get(directoryNodeId);
    if (directoryNode == null || directoryNode.getParticipantId() == null) {
      LOG.info(
          "Participant of Directory Node {} can't be resolved, running a full synchronization",
          directoryNodeId);
      applyUpdates();
    } else {
      applyUpdatesForParticipant(directoryNode.getParticipantId());
    }
  }

  private List<org.gbif.api.model.registry.Node> findRegistryNodes(int participantId) {
    return nodeMapper.list(
        NodeListParams.builder()
            .identifierType(IdentifierType.GBIF_PARTICIPANT)
            .identifier(String.valueOf(participantId))
            .page(new PagingRequest(0, DEFAULT_MAX_LIMIT))
            .build());
  }

  /**
   * Picks the Directory Node used as source for the Registry Node title. Uses the lowest id when a
   * participant has several nodes so the full and per-participant synchronizations agree.
   */
  @Nullable
  private Node findDirectoryNode(Participant participant) {
    if (participant.getNodes() == null) {
      return null;
    }
    return participant.getNodes().stream()
        .filter(n -> n.getId() != null)
        .min(Comparator.comparing(Node::getId))
        // the nodes embedded in the participant may be partial
        .map(n -> directoryNodeService.get(n.getId()))
        .orElse(null);
  }

  private static Node lowestId(Node n1, Node n2) {
    return n1.getId() != null && (n2.getId() == null || n1.getId() <= n2.getId()) ? n1 : n2;
  }

  private void syncRegistryNode(
      org.gbif.api.model.registry.Node registryNode,
      Participant participant,
      @Nullable Node directoryNode) {
    if (shouldUpdateRegistryNode(registryNode, participant, directoryNode)) {
      updateRegistryNode(registryNode, participant, directoryNode);
    }
  }

  /** Registry Nodes are never deleted automatically, the removal must be reviewed manually. */
  private static void flagMissingFromDirectory(
      org.gbif.api.model.registry.Node registryNode, int participantId) {
    LOG.warn(
        "Registry Node {} ({}) is linked to participant {} which is not in the Directory anymore."
            + " It requires manual review.",
        registryNode.getTitle(),
        registryNode.getKey(),
        participantId);
  }

  /** Create a Registry Node (in the database) from a Directory Participant and Node. */
  private void createRegistryNode(Participant participant, @Nullable Node directoryNode) {

    org.gbif.api.model.registry.Node registryNode =
        fillRegistryNode(new org.gbif.api.model.registry.Node(), participant, directoryNode);
    registryNode.setCreatedBy(DIRECTORY_UPDATE_USER);

    UUID registryNodeKey = withMyBatis.create(nodeMapper, registryNode);

    Identifier registryIdentifier = new Identifier();
    registryIdentifier.setType(IdentifierType.GBIF_PARTICIPANT);
    registryIdentifier.setIdentifier(participant.getId().toString());
    registryIdentifier.setCreatedBy(DIRECTORY_UPDATE_USER);

    withMyBatis.addIdentifier(identifierMapper, nodeMapper, registryNodeKey, registryIdentifier);

    LOG.info(
        "Node {} ({}) created by {}",
        registryNode.getTitle(),
        registryNode.getKey(),
        DIRECTORY_UPDATE_USER);
  }

  /** Update a Registry Node (in the database) from a Directory Participant and Node. */
  private void updateRegistryNode(
      org.gbif.api.model.registry.Node registryNode,
      Participant participant,
      @Nullable Node directoryNode) {
    registryNode = fillRegistryNode(registryNode, participant, directoryNode);
    registryNode.setModifiedBy(DIRECTORY_UPDATE_USER);

    nodeMapper.update(registryNode);
    LOG.info(
        "Node {} ({}) updated by {}",
        registryNode.getTitle(),
        registryNode.getKey(),
        DIRECTORY_UPDATE_USER);
  }

  /**
   * Check if a registry Node requires an update. Must be in sync with {@link
   * #fillRegistryNode(org.gbif.api.model.registry.Node, Participant, Node)}
   */
  private boolean shouldUpdateRegistryNode(
      org.gbif.api.model.registry.Node registryNode,
      Participant participant,
      @Nullable Node directoryNode) {

    String titleFromDirectory =
        directoryNode != null ? directoryNode.getName() : participant.getName();
    return !Objects.equals(registryNode.getTitle(), titleFromDirectory)
        || !Objects.equals(registryNode.getCountry(), participant.getCountryCode())
        || !Objects.equals(
            DirectoryRegistryMapping.PARTICIPATION_STATUS.get(participant.getParticipationStatus()),
            registryNode.getParticipationStatus())
        || !Objects.equals(
            DirectoryRegistryMapping.PARTICIPATION_TYPE.get(participant.getType()),
            registryNode.getType())
        || !Objects.equals(registryNode.getGbifRegion(), participant.getGbifRegion());
  }

  /**
   * Note: registryNode title and abbreviation are set from the Node from the Directory with a
   * fallback on Participant if no Node is available in the Directory. Must be in sync with {@link
   * #shouldUpdateRegistryNode(org.gbif.api.model.registry.Node, Participant, Node)}
   */
  private org.gbif.api.model.registry.Node fillRegistryNode(
      org.gbif.api.model.registry.Node registryNode,
      Participant participant,
      @Nullable Node directoryNode) {
    String titleFromDirectory =
        directoryNode != null ? directoryNode.getName() : participant.getName();
    registryNode.setTitle(titleFromDirectory);
    registryNode.setCountry(participant.getCountryCode());
    registryNode.setParticipationStatus(
        DirectoryRegistryMapping.PARTICIPATION_STATUS.get(participant.getParticipationStatus()));
    registryNode.setType(DirectoryRegistryMapping.PARTICIPATION_TYPE.get(participant.getType()));
    registryNode.setGbifRegion(participant.getGbifRegion());
    registryNode.setContinent(
        DirectoryRegistryMapping.GBIF_REGION_CONTINENT.get(participant.getGbifRegion()));

    return registryNode;
  }

  private static Integer findParticipantId(org.gbif.api.model.registry.Node node) {
    for (Identifier id : node.getIdentifiers()) {
      if (IdentifierType.GBIF_PARTICIPANT == id.getType()) {
        try {
          return Integer.parseInt(id.getIdentifier());
        } catch (NumberFormatException e) {
          LOG.error("Directory participantId is no integer: {}", id.getIdentifier());
        }
      }
    }
    return null;
  }
}
