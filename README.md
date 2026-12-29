[![DEV - Build Status](https://builds.gbif.org/job/registry/job/dev/badge/icon?subject=dev%20-%20branch%20status&style=flat-square)](https://builds.gbif.org/job/pipelines-multibranch/job/dev)
[![Crowdin](https://badges.crowdin.net/gbif-registry/localized.svg)](https://crowdin.com/project/gbif-registry)

# GBIF Registry

The GBIF Registry is a core component of the architecture responsible for providing the authoritative source of information on GBIF participants (Nodes), institutions (e.g. data publishers), datasets, networks their interrelationships and the means to identify and access them.

As a distributed network, the registry serves a central coordination mechanism, used for example to allow publishers to declare their existence and for data integrating components to discover how to access published datasets and interoperate with the publisher.

## Contributing
* All changes must go to the **dev** branch for testing before merging to master.
* PR are preferred for complex functionality. **Please target the dev branch**.
* Simple changes can be committed without review.

## Local Development

### Building
```mvn clean package```

### Running unit tests
```mvn verify```

### Running integration tests
Integration tests require Docker (Testcontainers for PostgreSQL and Elasticsearch).

```mvn verify -Pintegration-tests```

For development against real GBIF infrastructure (GBIF staff only), add the
`registry-local` profile from [**registry-ws**](registry-ws/README.md) to your `~/.m2/settings.xml`
and run:

```mvn verify -Pintegration-tests,registry-local```

## Code style

The registry uses the spotless-maven-plugin (import order, license header).
Please check the [motherpom](https://github.com/gbif/motherpom) project for some important configuration.

### Project files

Code style related files. **Please make sure you properly configure required IDE settings**:

- [gbif.importorder](./gbif.importorder) overrides default google package import order (for spotless-maven-plugin).
- [gbif-license-header](./gbif-license-header) provides default license header (for spotless-maven-plugin).
- [google-style.xml](./google-style.xml) java google code style, should be imported to IDE as a default one: Preferences → Editor → Code Style → Import scheme (gear next to 'Scheme' dropdown) → Intellij IDEA code style XML.
- [.editorconfig](./.editorconfig) formatting properties which overrides some inconvenient google ones (e.g. static imports at the beginning of imports list). Make sure editorconfig file is enabled in IDE: Preferences → Editor → Code Style → General → Enable EditorConfig support.


### Manual use of Spotless

Check the project follows code style conventions:

```
mvn spotless:check
```

Fix code style violations:

```
mvn spotless:apply
```

For more information see [documentation](https://github.com/diffplug/spotless/tree/master/plugin-maven).

## Secrets in Vault

Database credentials, app keys and other secrets can be read from Vault, see [docs/vault.md](docs/vault.md).

## Modules
 Project modules:
 - [**registry-cli**](registry-cli/README.md)
 - [**registry-directory**](registry-directory/README.md)
 - [**registry-doi**](registry-doi/README.md)
 - [**registry-domain**](registry-domain/README.md)
 - [**registry-events**](registry-events/README.md)
 - [**registry-examples**](registry-examples/README.md)
 - [**registry-identity**](registry-identity/README.md)
 - [**registry-integration-tests**](registry-integration-tests/README.md)
 - [**registry-mail**](registry-mail/README.md)
 - [**registry-messaging**](registry-messaging/README.md)
 - [**registry-metasync**](registry-metasync/README.md)
 - [**registry-oaipmh**](registry-oaipmh/README.md)
 - [**registry-persistence**](registry-persistence/README.md)
 - [**registry-pipelines**](registry-pipelines/README.md)
 - [**registry-search**](registry-search/README.md)
 - [**registry-security**](registry-security/README.md)
 - [**registry-service**](registry-service/README.md)
 - [**registry-surety**](registry-surety/README.md)
 - [**registry-ws**](registry-ws/README.md)
 - [**registry-ws-client**](registry-ws-client/README.md)
