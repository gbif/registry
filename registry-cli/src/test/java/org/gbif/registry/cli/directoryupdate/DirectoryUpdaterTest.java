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
import org.gbif.api.vocabulary.Country;
import org.gbif.api.vocabulary.IdentifierType;
import org.gbif.registry.persistence.mapper.IdentifierMapper;
import org.gbif.registry.persistence.mapper.NodeMapper;
import org.gbif.registry.persistence.mapper.params.NodeListParams;
import org.gbif.registry.service.WithMyBatis;

import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
public class DirectoryUpdaterTest {

  private static final int PARTICIPANT_ID = 42;

  @Mock private ParticipantService participantService;
  @Mock private NodeService nodeService;
  @Mock private NodeMapper nodeMapper;
  @Mock private IdentifierMapper identifierMapper;
  @Mock private WithMyBatis withMyBatis;

  private DirectoryUpdater updater;

  @BeforeEach
  public void setUp() {
    updater =
        new DirectoryUpdater(
            participantService, nodeService, nodeMapper, identifierMapper, withMyBatis);
  }

  @Test
  public void testParticipantUpdatesExistingRegistryNode() {
    Participant participant = participant();
    Node directoryNode = directoryNode(7, "GBIF Togo");
    participant.setNodes(Arrays.asList(directoryNode(9, null), directoryNode(7, null)));
    when(participantService.get(PARTICIPANT_ID)).thenReturn(participant);
    when(nodeService.get(7)).thenReturn(directoryNode);

    org.gbif.api.model.registry.Node registryNode = new org.gbif.api.model.registry.Node();
    registryNode.setKey(UUID.randomUUID());
    registryNode.setTitle("Old title");
    when(nodeMapper.list(any(NodeListParams.class)))
        .thenReturn(Collections.singletonList(registryNode));

    updater.applyUpdatesForParticipant(PARTICIPANT_ID);

    ArgumentCaptor<NodeListParams> params = ArgumentCaptor.forClass(NodeListParams.class);
    verify(nodeMapper).list(params.capture());
    assertEquals(IdentifierType.GBIF_PARTICIPANT, params.getValue().getIdentifierType());
    assertEquals(String.valueOf(PARTICIPANT_ID), params.getValue().getIdentifier());

    verify(nodeMapper).update(registryNode);
    // the title comes from the Directory node with the lowest id
    assertEquals("GBIF Togo", registryNode.getTitle());
    assertEquals(Country.TOGO, registryNode.getCountry());
    verify(withMyBatis, never()).create(any(), any());
  }

  @Test
  public void testParticipantCreatesMissingRegistryNode() {
    when(participantService.get(PARTICIPANT_ID)).thenReturn(participant());
    when(nodeMapper.list(any(NodeListParams.class))).thenReturn(Collections.emptyList());
    UUID key = UUID.randomUUID();
    when(withMyBatis.create(eq(nodeMapper), any(org.gbif.api.model.registry.Node.class)))
        .thenReturn(key);

    updater.applyUpdatesForParticipant(PARTICIPANT_ID);

    ArgumentCaptor<Identifier> identifier = ArgumentCaptor.forClass(Identifier.class);
    verify(withMyBatis)
        .addIdentifier(eq(identifierMapper), eq(nodeMapper), eq(key), identifier.capture());
    assertEquals(IdentifierType.GBIF_PARTICIPANT, identifier.getValue().getType());
    assertEquals(String.valueOf(PARTICIPANT_ID), identifier.getValue().getIdentifier());
  }

  @Test
  public void testParticipantRemovedFromDirectoryIsNotDeleted() {
    when(participantService.get(PARTICIPANT_ID)).thenReturn(null);
    org.gbif.api.model.registry.Node registryNode = new org.gbif.api.model.registry.Node();
    registryNode.setKey(UUID.randomUUID());
    when(nodeMapper.list(any(NodeListParams.class)))
        .thenReturn(Collections.singletonList(registryNode));

    updater.applyUpdatesForParticipant(PARTICIPANT_ID);

    verify(nodeMapper, never()).update(any());
    verify(nodeMapper, never()).delete(any());
    verify(withMyBatis, never()).create(any(), any());
  }

  @Test
  public void testDirectoryNodeResolvesParticipant() {
    Node directoryNode = directoryNode(7, "GBIF Togo");
    when(nodeService.get(7)).thenReturn(directoryNode);
    when(participantService.get(PARTICIPANT_ID)).thenReturn(null);
    when(nodeMapper.list(any(NodeListParams.class))).thenReturn(Collections.emptyList());

    updater.applyUpdatesForDirectoryNode(7);

    verify(participantService).get(PARTICIPANT_ID);
  }

  @Test
  public void testUnresolvedDirectoryNodeRunsFullSync() {
    when(nodeService.get(7)).thenReturn(null);
    when(participantService.list(any(), any(PagingRequest.class)))
        .thenReturn(new PagingResponse<>(0L, 0, 0L, Collections.emptyList()));
    when(nodeService.list(any(), any(PagingRequest.class)))
        .thenReturn(new PagingResponse<>(0L, 0, 0L, Collections.emptyList()));
    when(nodeMapper.list(any(NodeListParams.class))).thenReturn(Collections.emptyList());

    updater.applyUpdatesForDirectoryNode(7);

    verify(participantService).list(any(), any(PagingRequest.class));
    verify(participantService, never()).get(any());
  }

  private static Participant participant() {
    Participant participant = new Participant();
    participant.setId(PARTICIPANT_ID);
    participant.setName("Togo");
    participant.setCountryCode(Country.TOGO);
    return participant;
  }

  private static Node directoryNode(int id, String name) {
    Node node = new Node();
    node.setId(id);
    node.setName(name);
    node.setParticipantId(PARTICIPANT_ID);
    return node;
  }
}
