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
import org.gbif.common.messaging.config.MessagingConfiguration;
import org.gbif.registry.cli.common.DbConfiguration;
import org.gbif.registry.cli.common.DirectoryConfiguration;
import org.gbif.registry.cli.common.vault.VaultConfiguration;

import java.util.StringJoiner;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParametersDelegate;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/** A configuration exclusively for DirectoryUpdater. */
public class DirectoryUpdateConfiguration {

  /** Reads configuration secrets from Vault when set. */
  public VaultConfiguration vault;

  @ParametersDelegate @Valid @NotNull public DbConfiguration db = new DbConfiguration();

  @ParametersDelegate @Valid @NotNull
  public DirectoryConfiguration directory = new DirectoryConfiguration();

  @NotNull
  @Parameter(names = "--start-time")
  public String startTime;

  @NotNull
  @Parameter(names = "--frequency-in-hour")
  public Integer frequencyInHour = 24;

  /**
   * RabbitMQ connection used to listen for {@link DirectoryChangedMessage}s published by the
   * Directory. When not configured, only the scheduled synchronization runs.
   */
  @Valid public MessagingConfiguration messaging;

  @NotNull
  @Parameter(names = "--queue-name")
  public String queueName = "directory-changed-registry";

  @NotNull
  @Parameter(names = "--exchange")
  public String exchange = "directory";

  @NotNull
  @Parameter(names = "--routing-key")
  public String routingKey = DirectoryChangedMessage.ROUTING_KEY;

  @Override
  public String toString() {
    return new StringJoiner(", ", DirectoryUpdateConfiguration.class.getSimpleName() + "[", "]")
        .add("db=" + db)
        .add("directory=" + directory)
        .add("startTime='" + startTime + "'")
        .add("frequencyInHour=" + frequencyInHour)
        .add("messaging=" + messaging)
        .add("queueName='" + queueName + "'")
        .add("exchange='" + exchange + "'")
        .add("routingKey='" + routingKey + "'")
        .toString();
  }
}
