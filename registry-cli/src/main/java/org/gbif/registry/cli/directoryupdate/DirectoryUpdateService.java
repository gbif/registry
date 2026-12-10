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

import org.gbif.common.messaging.DefaultMessageRegistry;
import org.gbif.common.messaging.MessageListener;
import org.gbif.common.messaging.api.MessageRegistry;
import org.gbif.common.messaging.api.messages.DirectoryChangedMessage;
import org.gbif.registry.cli.common.spring.SpringContextBuilder;
import org.gbif.registry.service.WithMyBatis;
import org.gbif.ws.json.JacksonJsonObjectMapperProvider;

import java.io.IOException;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;

import com.google.common.util.concurrent.AbstractIdleService;

/**
 * Service that will periodically get the list of participants and nodes from the Directory and
 * update the registry data if required. When messaging is configured it also listens for {@link
 * DirectoryChangedMessage}s so changes made in the Directory are propagated right away. This
 * service will NOT remove nodes that are not available in the Directory.
 */
@SuppressWarnings("UnstableApiUsage")
public class DirectoryUpdateService extends AbstractIdleService {

  private static final Logger LOG = LoggerFactory.getLogger(DirectoryUpdateService.class);

  // avoid using 0
  private static final int DEFAULT_START_HOUR = 5;
  private static final int DEFAULT_START_MINUTE = 34;
  private static final int DEFAULT_FREQUENCY = 24;

  private Integer frequencyInHour;
  private Integer startHour;
  private Integer startMinute;

  private ScheduledExecutorService scheduler;
  private DirectoryUpdater directoryUpdater;
  private ApplicationContext context;
  private DirectoryUpdateConfiguration config;
  private MessageListener listener;

  public DirectoryUpdateService(DirectoryUpdateConfiguration config) {
    this(
        config,
        SpringContextBuilder.create()
            .withDbConfiguration(config.db)
            .withDirectoryConfiguration(config.directory)
            .withComponents(DirectoryUpdater.class, WithMyBatis.class)
            .build(),
        Executors.newScheduledThreadPool(1));
  }

  // separate method in order to have an option to configure context manually
  public DirectoryUpdateService(
      DirectoryUpdateConfiguration config,
      ApplicationContext context,
      ScheduledExecutorService scheduler) {
    this.config = config;
    this.context = context;
    this.scheduler = scheduler;
    this.directoryUpdater = context.getBean(DirectoryUpdater.class);
    this.frequencyInHour = ObjectUtils.defaultIfNull(config.frequencyInHour, DEFAULT_FREQUENCY);

    if (StringUtils.contains(config.startTime, ":")) {
      String[] timeParts = config.startTime.split(":");
      this.startHour = NumberUtils.toInt(timeParts[0], DEFAULT_START_HOUR);
      this.startMinute = NumberUtils.toInt(timeParts[1], DEFAULT_START_MINUTE);
    } else {
      this.startHour = null;
      this.startMinute = null;
    }
  }

  @Override
  protected void startUp() throws IOException {
    // the listener first: if it fails nothing is running, AbstractIdleService doesn't call
    // shutDown() after a failed startUp()
    try {
      startListener();
    } catch (IOException | RuntimeException e) {
      closeListener();
      throw e;
    }
    startScheduler();
  }

  private void startScheduler() {
    long initialDelay = 0;
    if (startHour != null && startMinute != null) {
      LocalTime t = LocalTime.of(startHour, startMinute);
      initialDelay = LocalTime.now().until(t, ChronoUnit.MINUTES);
    }

    // if the delay is passed
    if (initialDelay < 0) {
      initialDelay = initialDelay + ChronoUnit.DAYS.getDuration().toMinutes();
    }

    LOG.info("DirectoryUpdateService Starting in {} minute(s)", initialDelay);

    scheduler.scheduleAtFixedRate(
        this::runScheduledUpdate,
        initialDelay,
        frequencyInHour * (ChronoUnit.HOURS.getDuration().toMinutes()),
        TimeUnit.MINUTES);
  }

  private void runScheduledUpdate() {
    // an uncaught exception would cancel all the future executions
    try {
      directoryUpdater.applyUpdates();
    } catch (Exception e) {
      LOG.error("Scheduled Directory update failed", e);
    }
  }

  private void startListener() throws IOException {
    if (config.messaging == null) {
      LOG.info("No messaging configured, changes from the Directory are only applied on schedule");
      return;
    }

    // the exchange and routing key can be overridden in the configuration
    MessageRegistry messageRegistry = new DefaultMessageRegistry();
    messageRegistry.register(DirectoryChangedMessage.class, config.exchange, config.routingKey);
    listener =
        new MessageListener(
            config.messaging.getConnectionParameters(),
            messageRegistry,
            JacksonJsonObjectMapperProvider.getObjectMapper(),
            1);
    // a single thread: updates are serialized anyway by the DirectoryUpdater
    listener.listen(
        config.queueName,
        config.routingKey,
        config.exchange,
        1,
        new DirectoryChangedCallback(directoryUpdater));
    LOG.info(
        "Listening for Directory changes on queue {} (exchange {}, routing key {})",
        config.queueName,
        config.exchange,
        config.routingKey);
  }

  @Override
  protected void shutDown() {
    closeListener();
    scheduler.shutdown();
  }

  private void closeListener() {
    if (listener != null) {
      listener.close();
      listener = null;
    }
  }

  public ApplicationContext getContext() {
    return context;
  }
}
