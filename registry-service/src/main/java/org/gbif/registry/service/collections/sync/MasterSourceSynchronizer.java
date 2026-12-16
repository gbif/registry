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
package org.gbif.registry.service.collections.sync;

import org.gbif.api.model.collections.Collection;
import org.gbif.api.model.collections.CollectionEntityType;
import org.gbif.api.model.collections.Institution;
import org.gbif.api.model.registry.Comment;
import org.gbif.api.model.registry.Dataset;
import org.gbif.api.model.registry.Organization;
import org.gbif.api.service.collections.CollectionService;
import org.gbif.api.service.collections.InstitutionService;
import org.gbif.api.service.registry.OrganizationService;
import org.gbif.api.vocabulary.collections.Source;
import org.gbif.registry.events.DeleteEvent;
import org.gbif.registry.events.EventManager;
import org.gbif.registry.events.UpdateEvent;
import org.gbif.registry.events.collections.MasterSourceMetadataAddedEvent;
import org.gbif.registry.mail.BaseEmailModel;
import org.gbif.registry.mail.EmailCategory;
import org.gbif.registry.mail.EmailSender;
import org.gbif.registry.mail.collections.CollectionsEmailManager;
import org.gbif.registry.persistence.mapper.collections.CollectionMapper;
import org.gbif.registry.persistence.mapper.collections.dto.MasterSourceOrganizationDto;
import org.gbif.registry.service.RegistryDatasetService;
import org.gbif.registry.service.collections.converters.CollectionConverter;
import org.gbif.registry.service.collections.converters.InstitutionConverter;
import org.gbif.vocabulary.client.ConceptClient;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.google.common.base.Throwables;
import com.google.common.eventbus.Subscribe;

import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;

import static com.google.common.base.Preconditions.checkArgument;
import static org.gbif.registry.security.UserRoles.GRSCICOLL_ADMIN_ROLE;

/**
 * Keeps GRSciColl entities in sync with their master source (dataset or organization).
 *
 * <p>Changes and deletions of a source are triggered by registry events, so they come with the
 * authentication of the request that changed the source (e.g. an IPT), which usually has no
 * GRSciColl role. These syncs therefore run after the source change is committed, each in its own
 * transaction and with the GRSciColl admin role added to the caller's authentication (keeping the
 * caller's name for auditing). A failing sync is logged and never breaks the change of the source.
 */
@Slf4j
@Component
public class MasterSourceSynchronizer {

  static final String SYNC_PRINCIPAL = "registry-master-source-sync";

  private final CollectionService collectionService;
  private final InstitutionService institutionService;
  private final OrganizationService organizationService;
  private final RegistryDatasetService registryDatasetService;
  private final CollectionMapper collectionMapper;
  private final CollectionsEmailManager emailManager;
  private final EmailSender emailSender;
  private final ConceptClient conceptClient;
  private final TransactionTemplate transactionTemplate;

  @Autowired
  public MasterSourceSynchronizer(
      CollectionService collectionService,
      InstitutionService institutionService,
      OrganizationService organizationService,
      RegistryDatasetService registryDatasetService,
      CollectionMapper collectionMapper,
      CollectionsEmailManager emailManager,
      EmailSender emailSender,
      EventManager eventManager,
      ConceptClient conceptClient,
      PlatformTransactionManager transactionManager) {
    this.collectionService = collectionService;
    this.institutionService = institutionService;
    this.organizationService = organizationService;
    this.registryDatasetService = registryDatasetService;
    this.collectionMapper = collectionMapper;
    this.emailManager = emailManager;
    this.emailSender = emailSender;
    this.conceptClient = conceptClient;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    // syncs run after the caller's transaction committed, so each one needs its own
    this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    eventManager.register(this);
  }

  @Subscribe
  public <T> void syncMasterSourceChange(UpdateEvent<T> event) {
    if (Dataset.class.isAssignableFrom(event.getObjectClass())
        || Organization.class.isAssignableFrom(event.getObjectClass())) {
      afterCommit(() -> doSyncMasterSourceChange(event));
    }
  }

  private <T> void doSyncMasterSourceChange(UpdateEvent<T> event) {
    if (Dataset.class.isAssignableFrom(event.getObjectClass())) {
      Dataset updatedDataset = (Dataset) event.getNewObject();

      // find if there is any collection whose master source is this dataset
      List<Collection> collectionFound =
          collectionService.findByMasterSource(Source.DATASET, updatedDataset.getKey().toString());

      if (collectionFound.size() > 1) {
        log.warn(
            "Multiple collections found with master source dataset {}", updatedDataset.getKey());
      }

      collectionFound.forEach(
          collection ->
              runSync(
                  "collection " + collection.getKey() + " from dataset " + updatedDataset.getKey(),
                  () -> {
                    log.info(
                        "Updating collection {} with changes from dataset {}",
                        collection.getKey(),
                        updatedDataset.getKey());

                    // update the collection
                    Organization publishingOrganization =
                        organizationService.get(updatedDataset.getPublishingOrganizationKey());

                    updateCollection(updatedDataset, publishingOrganization, collection);
                  }));

    } else if (Organization.class.isAssignableFrom(event.getObjectClass())) {
      Organization updatedOrganization = (Organization) event.getNewObject();

      // find if there is any institution whose master source is this organization
      List<Institution> institutionFound =
          institutionService.findByMasterSource(
              Source.ORGANIZATION, updatedOrganization.getKey().toString());

      if (institutionFound.size() > 1) {
        log.warn(
            "Multiple institutions found with master source organization {}",
            updatedOrganization.getKey());
      }

      // update the institutions
      institutionFound.forEach(
          institution ->
              runSync(
                  "institution "
                      + institution.getKey()
                      + " from organization "
                      + updatedOrganization.getKey(),
                  () -> {
                    log.info(
                        "Updating institution {} with changes from organization {}",
                        institution.getKey(),
                        updatedOrganization.getKey());
                    updateInstitution(updatedOrganization, institution);
                  }));

      // find if there are collections whose master source is a dataset with this organization as
      // publisher since the collections get some info from the publishing organization
      List<MasterSourceOrganizationDto> collectionsFound =
          collectionMapper.findByDatasetOrganizationAsMasterSource(updatedOrganization.getKey());

      // update the collections found
      collectionsFound.forEach(
          dto ->
              runSync(
                  "collection "
                      + dto.getCollectionKey()
                      + " from organization "
                      + updatedOrganization.getKey(),
                  () -> {
                    log.info(
                        "Updating collection {} with changes from organization {} and dataset {} as source",
                        dto.getCollectionKey(),
                        updatedOrganization.getKey(),
                        dto.getDatasetKey());

                    Dataset dataset = registryDatasetService.get(dto.getDatasetKey());
                    Collection collection = collectionService.get(dto.getCollectionKey());

                    updateCollection(dataset, updatedOrganization, collection);
                  }));
    }
  }

  @Subscribe
  public <T> void syncDeletedMasterSource(DeleteEvent<T> event) {
    if (Dataset.class.isAssignableFrom(event.getObjectClass())
        || Organization.class.isAssignableFrom(event.getObjectClass())) {
      afterCommit(() -> doSyncDeletedMasterSource(event));
    }
  }

  private <T> void doSyncDeletedMasterSource(DeleteEvent<T> event) {
    if (Dataset.class.isAssignableFrom(event.getObjectClass())) {
      Dataset dataset = (Dataset) event.getOldObject();

      // find if there is any collection whose master source is this dataset
      List<Collection> collectionFound =
          collectionService.findByMasterSource(Source.DATASET, dataset.getKey().toString());

      collectionFound.forEach(
          collection -> {
            log.info(
                "Master source dataset {} of collection {} deleted",
                dataset.getKey(),
                collection.getKey());

            boolean synced =
                runSync(
                    "deleted master source dataset "
                        + dataset.getKey()
                        + " of collection "
                        + collection.getKey(),
                    () -> {
                      // remove the metadata
                      collectionService.deleteMasterSourceMetadata(collection.getKey());

                      // create comment
                      Comment comment = new Comment();
                      comment.setContent(
                          "The master source of this collection used to be a dataset that was deleted: "
                              + dataset.getKey().toString());
                      collectionService.addComment(collection.getKey(), comment);
                    });

            if (!synced) {
              return;
            }

            sendEmail(
                collection.getKey(),
                collection.getName(),
                CollectionEntityType.COLLECTION,
                dataset.getKey(),
                dataset.getTitle(),
                "dataset");
          });
    } else if (Organization.class.isAssignableFrom(event.getObjectClass())) {
      Organization organization = (Organization) event.getOldObject();

      // find if there is any institution whose master source is this organization
      List<Institution> institutionFound =
          institutionService.findByMasterSource(
              Source.ORGANIZATION, organization.getKey().toString());

      institutionFound.forEach(
          institution -> {
            log.info(
                "Master source organization {} of institution {} deleted",
                organization.getKey(),
                institution.getKey());

            boolean synced =
                runSync(
                    "deleted master source organization "
                        + organization.getKey()
                        + " of institution "
                        + institution.getKey(),
                    () -> {
                      // remove the metadata
                      institutionService.deleteMasterSourceMetadata(institution.getKey());

                      // create comment
                      Comment comment = new Comment();
                      comment.setContent(
                          "The master source of this institution used to be an organization that was deleted: "
                              + organization.getKey().toString());
                      institutionService.addComment(institution.getKey(), comment);
                    });

            if (!synced) {
              return;
            }

            // send email
            sendEmail(
                institution.getKey(),
                institution.getName(),
                CollectionEntityType.INSTITUTION,
                organization.getKey(),
                organization.getTitle(),
                "organization");
          });
    }
  }

  /**
   * Runs the sync once the current transaction is committed, so it sees the committed source and
   * nothing is synced if the source change is rolled back. Runs straight away if there is no
   * transaction.
   */
  private void afterCommit(Runnable sync) {
    Runnable safeSync =
        () -> {
          try {
            sync.run();
          } catch (Exception e) {
            log.error("Master source sync failed", e);
          }
        };

    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              safeSync.run();
            }
          });
    } else {
      safeSync.run();
    }
  }

  /**
   * Runs a sync action in its own transaction, with the GRSciColl admin role added to the current
   * authentication. Errors are logged and not propagated so they don't affect the caller.
   *
   * @return true if the sync was successful
   */
  private boolean runSync(String description, Runnable syncAction) {
    SecurityContext originalContext = SecurityContextHolder.getContext();
    try {
      SecurityContextHolder.setContext(createSyncSecurityContext(originalContext));
      transactionTemplate.executeWithoutResult(status -> syncAction.run());
      return true;
    } catch (Exception e) {
      log.error("Master source sync failed for {}", description, e);
      return false;
    } finally {
      SecurityContextHolder.setContext(originalContext);
    }
  }

  private static SecurityContext createSyncSecurityContext(SecurityContext originalContext) {
    Authentication original = originalContext.getAuthentication();

    String principal = SYNC_PRINCIPAL;
    List<GrantedAuthority> authorities = new ArrayList<>();
    if (original != null && original.getName() != null) {
      // keep the name of who triggered the change for auditing
      principal = original.getName();
      authorities.addAll(original.getAuthorities());
    }
    authorities.add(new SimpleGrantedAuthority(GRSCICOLL_ADMIN_ROLE));

    SecurityContext syncContext = SecurityContextHolder.createEmptyContext();
    syncContext.setAuthentication(
        new UsernamePasswordAuthenticationToken(principal, null, authorities));
    return syncContext;
  }

  private void sendEmail(
      UUID entityKey,
      String name,
      CollectionEntityType collectionEntityType,
      UUID masterSourceEntityKey,
      String masterSourceName,
      String masterSourceType) {
    // send email
    try {
      BaseEmailModel emailModel =
          emailManager.generateMasterSourceDeletedEmailModel(
              entityKey,
              name,
              collectionEntityType,
              masterSourceEntityKey,
              masterSourceName,
              masterSourceType);
      emailSender.send(emailModel, EmailCategory.COLLECTIONS);
    } catch (Exception e) {
      log.error("Couldn't send email for GRSciColl master source deleted", e);
    }
  }

  @Subscribe
  public void syncNewMasterSource(MasterSourceMetadataAddedEvent event) {
    if (event.getMetadata().getSource() == Source.DATASET) {
      Collection collection = collectionService.get(event.getCollectionEntityKey());
      checkArgument(
          collection != null, "Collection not found for key " + event.getCollectionEntityKey());

      Dataset dataset =
          registryDatasetService.get(UUID.fromString(event.getMetadata().getSourceId()));
      Organization publishingOrganization =
          organizationService.get(dataset.getPublishingOrganizationKey());

      log.info(
          "Updating collection {} with new master source dataset {}",
          collection.getKey(),
          dataset.getKey());

      updateCollection(dataset, publishingOrganization, collection);
    } else if (event.getMetadata().getSource() == Source.ORGANIZATION) {
      Institution institution = institutionService.get(event.getCollectionEntityKey());
      checkArgument(
          institution != null, "Institution not found for key " + event.getCollectionEntityKey());

      Organization organization =
          organizationService.get(UUID.fromString(event.getMetadata().getSourceId()));

      log.info(
          "Updating institution {} with new master source organization {}",
          institution.getKey(),
          organization.getKey());

      updateInstitution(organization, institution);
    }
  }

  private void updateCollection(
      Dataset dataset, Organization publishingOrganization, Collection existingCollection) {
    Collection convertedCollection =
        CollectionConverter.convertFromDataset(
            dataset, publishingOrganization, existingCollection, conceptClient);

    // create new identifiers
    if (convertedCollection.getIdentifiers().stream().anyMatch(i -> i.getKey() == null)) {
      convertedCollection.getIdentifiers().stream()
          .filter(i -> i.getKey() == null)
          .forEach(i -> collectionService.addIdentifier(existingCollection.getKey(), i));
      // update the identifiers to pass the constraints validations when updating the entity
      convertedCollection.setIdentifiers(
          collectionService.listIdentifiers(existingCollection.getKey()));
    }

    // replace contacts
    try {
      collectionService.replaceContactPersons(
          existingCollection.getKey(), convertedCollection.getContactPersons());
    } catch (ConstraintViolationException e) {
      log.error(
          "Invalid contacts updating collection {} with dataset {}",
          convertedCollection.getKey(),
          dataset.getKey(),
          e);
      Throwables.propagate(e);
    }

    try {
      // update collection
      collectionService.update(convertedCollection, false);
    } catch (Exception ex) {
      log.error(
          "Error while updating collection {} with dataset {}",
          convertedCollection.getKey(),
          dataset.getKey(),
          ex);
      Throwables.propagate(ex);
    }
  }

  private void updateInstitution(Organization organization, Institution existingInstitution) {
    Institution convertedInstitution =
        InstitutionConverter.convertFromOrganization(organization, existingInstitution);

    try {
      // replace contacts
      institutionService.replaceContactPersons(
          existingInstitution.getKey(), convertedInstitution.getContactPersons());
    } catch (ConstraintViolationException e) {
      log.error(
          "Invalid contacts updating institution {} with organization {}",
          convertedInstitution.getKey(),
          organization.getKey(),
          e);
      Throwables.propagate(e);
    }

    try {
      // update institution
      institutionService.update(convertedInstitution, false);
    } catch (Exception ex) {
      log.error(
          "Error while updating institution {} with organization {}",
          convertedInstitution.getKey(),
          organization.getKey(),
          ex);
      Throwables.propagate(ex);
    }
  }
}
