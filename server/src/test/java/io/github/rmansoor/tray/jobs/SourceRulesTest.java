package io.github.rmansoor.tray.jobs;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.registry.ApiException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Allowed folders (CWDI-371): what a caller may run once the rules are on. */
class SourceRulesTest {

  private static final SourceRules RULES = new SourceRules(Map.of(
      "submitter", List.of("file:/etl/finance/", "repository:prod:/public/finance", "repository:/public/shared"),
      "default", List.of("file:C:\\etl\\shared"),
      "admin", List.of("any"),
      "nobody", List.of()));

  private static JobSource file(String path) {
    return new JobSource("file", path, null);
  }

  private static JobSource repo(String repository, String path) {
    return new JobSource("repository", path, repository);
  }

  private static void allowed(SourceRules rules, JobSource s, String caller) {
    assertThatCode(() -> rules.check(s, caller)).as("%s %s", caller, s).doesNotThrowAnyException();
  }

  private static void refused(SourceRules rules, JobSource s, String caller) {
    assertThatThrownBy(() -> rules.check(s, caller)).as("%s %s", caller, s).isInstanceOf(ApiException.class)
        .satisfies(e -> {
          ApiException a = (ApiException) e;
          org.assertj.core.api.Assertions.assertThat(a.code()).isEqualTo("source_not_allowed");
          org.assertj.core.api.Assertions.assertThat(a.status().value()).isEqualTo(403);
        });
  }

  @Test
  void builtInDefaultAllowsRepositoryObjectsButNoFiles() {
    SourceRules nothingSet = new SourceRules(Map.of());
    for (String caller : List.of("admin", "submitter", "pipelines")) {
      allowed(nothingSet, repo("prod", "/public/finance/load.ktr"), caller);
      allowed(nothingSet, repo("dev", "/home/someone/x.kjb"), caller);
      refused(nothingSet, file("/etl/finance/load.ktr"), caller);
      refused(nothingSet, file("../../anything.ktr"), caller);
      refused(nothingSet, file("s3://bucket/x.ktr"), caller);
      refused(nothingSet, repo("prod", "/public/../home/x"), caller);
    }
    org.assertj.core.api.Assertions.assertThat(nothingSet.on()).isTrue();
    org.assertj.core.api.Assertions.assertThat(new SourceRules(null).allowed()).isEqualTo(SourceRules.BUILT_IN);
    assertThatThrownBy(() -> nothingSet.check(file("/etl/x.ktr"), "submitter"))
        .hasMessageContaining("tray.sources.allowed.submitter=file:");
  }

  @Test
  void settingAnyRuleReplacesTheBuiltInDefault() {
    SourceRules adminOnly = new SourceRules(Map.of("admin", List.of("any")));
    org.assertj.core.api.Assertions.assertThat(adminOnly.on()).isTrue();
    allowed(adminOnly, file("/etl/x.ktr"), "admin");
    refused(adminOnly, repo("prod", "/public/x.ktr"), "submitter");
    SourceRules open = new SourceRules(Map.of("default", List.of("any")));
    org.assertj.core.api.Assertions.assertThat(open.on()).isFalse();
    allowed(open, file("/etl/x.ktr"), "submitter");
  }

  @Test
  void offAllowsEverything() {
    SourceRules off = SourceRules.off();
    allowed(off, file("../../anything.ktr"), "submitter");
    allowed(off, file("s3://bucket/x.ktr"), "pipelines");
    allowed(off, repo("prod", "/home/someone/x"), "submitter");
  }

  @Test
  void filesInAnAllowedFolderAndBelow() {
    allowed(RULES, file("/etl/finance/load.ktr"), "submitter");
    allowed(RULES, file("/etl/finance/monthly/close.kjb"), "submitter");
    refused(RULES, file("/etl/finance2/load.ktr"), "submitter"); // a sibling with the same start
    refused(RULES, file("/etl/hr/pay.ktr"), "submitter");
    refused(RULES, file("/etl/Finance/load.ktr"), "submitter"); // letter case counts
  }

  @Test
  void noWayOutOfTheFolder() {
    refused(RULES, file("/etl/finance/../hr/pay.ktr"), "submitter");
    refused(RULES, file("/etl/finance/./x.ktr"), "submitter");
    refused(RULES, file("etl/finance/load.ktr"), "submitter");
    refused(RULES, file("file:///etl/finance/load.ktr"), "submitter");
    refused(RULES, file("zip:/etl/finance/a.zip!/x.ktr"), "submitter");
    refused(RULES, repo("prod", "/public/finance/../hr/pay"), "submitter");
  }

  @Test
  void repositoryFoldersInOneRepositoryOrAny() {
    allowed(RULES, repo("prod", "/public/finance/close"), "submitter");
    refused(RULES, repo("test", "/public/finance/close"), "submitter"); // only in prod
    allowed(RULES, repo("test", "/public/shared/x"), "submitter");
    allowed(RULES, repo("prod", "/public/shared/x"), "submitter");
    refused(RULES, repo("prod", "/home/someone/x"), "submitter");
    refused(RULES, file("/public/finance/close"), "submitter"); // a repository folder doesn't allow files
  }

  @Test
  void callersWithoutAnEntryGetTheDefaultAndAnEmptyEntryAllowsNothing() {
    allowed(RULES, file("C:\\etl\\shared\\x.ktr"), "pipelines");
    refused(RULES, file("/etl/finance/load.ktr"), "pipelines");
    refused(RULES, file("/etl/finance/load.ktr"), "nobody");
    allowed(RULES, file("/anywhere/at/all.ktr"), "admin");

    SourceRules noDefault = new SourceRules(Map.of("submitter", List.of("file:/etl")));
    refused(noDefault, file("/etl/x.ktr"), "pipelines");
  }

  @Test
  void badEntriesStopStartUp() {
    for (String bad : List.of("/etl", "file:etl", "file:/etl/../x", "repository:prod", "ftp:/x", "file:s3://b/x")) {
      assertThatThrownBy(() -> new SourceRules(Map.of("submitter", List.of(bad)))).as(bad)
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tray.sources.allowed.submitter");
    }
  }
}
