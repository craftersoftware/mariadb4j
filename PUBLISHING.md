# Publishing Crafter's MariaDB4j fork

Publish to `https://maven.pkg.github.com/craftersoftware/mariadb4j` from `develop`.
GitHub requires lowercase Maven artifact IDs, so `mariaDB4j*` artifact IDs are
now `mariadb4j*`. The group remains `org.craftercms.mariaDB4j`; Java packages,
classes and source directory names do not change. Update downstream coordinates
when migrating. Existing mixed-case Central releases remain available.

```sh
./mvnw --batch-mode --no-transfer-progress clean deploy -Pgithub-packages
```

Run from the repository root. The `github-packages` profile adds `DBs` to the
reactor, building all three platform binary JARs, the lite/root parent POMs and
all Java modules together. This avoids publishing a parent separately and then
attempting to redeploy the same version. Deployment is deferred until the full
reactor succeeds. Linux binaries are downloaded by the existing Ant preparation
step; macOS and Alpine binaries use the existing checked-in resources. Keep
those resources current before publishing a database upgrade.

For the initial CMS migration, publish Java modules/parents at **3.4.0.0** and
native binaries at **12.3.4** under the new lowercase artifact IDs. The executable
artifact is `org.craftercms.mariaDB4j:mariadb4j-app:3.4.0.0`. Include its checksum
sidecars. Source and Javadoc attachments remain enabled. Signing remains optional
via `-Prelease-sign-artifacts`; GitHub publishing does not require a signing key.

## Authentication

Configure a `github` server in `~/.m2/settings.xml`:

```xml
<settings>
  <servers>
    <server>
      <id>github</id>
      <username>${env.GITHUB_ACTOR}</username>
      <password>${env.GITHUB_TOKEN}</password>
    </server>
  </servers>
</settings>
```

For local publishing, use a classic PAT with `write:packages` and access to the
publishing repository. Before running Maven locally, set `GITHUB_ACTOR` to your GitHub
username and `GITHUB_TOKEN` to that PAT; the settings above read both variables.
Never commit tokens. The manual **Publish Maven packages**
workflow uses its own repository's `GITHUB_TOKEN` with `packages:write` and runs
only in the upstream `craftersoftware` repository. No Sonatype credentials are
needed. Choose the reviewed branch/tag in the workflow; no push or PR event
publishes artifacts. Existing Central releases remain available. Do not overwrite
versions already published to GitHub; use a new version for future releases.

Before merging CMS consumer PRs, publish every version required by both CMS
branches, then run clean-cache builds with a classic PAT with `read:packages`.
GitHub Maven packages require authentication even when public.

Consumers must also add the download repository to their own `pom.xml` (or to a
parent POM they inherit), or declare it in an active profile of
`~/.m2/settings.xml`. Use ID `github` to match the server above, and set
`GITHUB_ACTOR` and `GITHUB_TOKEN` using the read-only PAT. The
`distributionManagement` URL in this project is only used for publishing.

```xml
<repositories>
  <repository>
    <id>github</id>
    <url>https://maven.pkg.github.com/craftersoftware/mariadb4j</url>
  </repository>
</repositories>
```
