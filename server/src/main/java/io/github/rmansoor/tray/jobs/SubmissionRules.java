package io.github.rmansoor.tray.jobs;

import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.registry.ApiException;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/**
 * What a caller may ask a worker to run: the checks on a job's source, parameters, variables and labels. Submitting a
 * job (CWDI-187) and reading a transformation's rows (CWDI-332) both go through here, so reading rows never reaches
 * further than submitting. The source's own rules (type, path, repository) are on {@link JobSource}; which folders a caller may run
 * from are {@link SourceRules}.
 */
public final class SubmissionRules {

  private static final org.slf4j.Logger audit = org.slf4j.LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  /** Parameter and variable names, as in the contract's NamedValues. */
  static final Pattern NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,127}$");
  static final int MAX_NAMED_VALUES = 100;
  static final int MAX_VALUE_LENGTH = 4096;

  /** The checked values, as sorted copies; absent maps are empty. */
  public record Checked(Map<String, String> parameters, Map<String, String> variables,
      Map<String, String> requiredLabels, Map<String, String> preferredLabels) {}

  private SubmissionRules() {}

  /**
   * @param caller who asks: {@code admin}, {@code submitter} or a named submit token
   * @throws ApiException 400 {@code invalid_request} with the reason, or 403 {@code source_not_allowed} when the
   *     source is outside the caller's allowed folders (CWDI-371)
   */
  public static Checked check(JobSource source, Map<String, String> parameters, Map<String, String> variables,
      Map<String, String> requiredLabels, Map<String, String> preferredLabels, SourceRules sources, String caller) {
    Map<String, String> p = checkNamedValues("parameters", parameters);
    Map<String, String> v = checkNamedValues("variables", variables);
    Map<String, String> labels = requiredLabels == null ? Map.of() : new TreeMap<>(requiredLabels);
    if (labels.size() > MAX_NAMED_VALUES) {
      throw invalid("requiredLabels has more than " + MAX_NAMED_VALUES + " entries");
    }
    Map<String, String> preferred = preferredLabels == null ? Map.of() : new TreeMap<>(preferredLabels);
    if (preferred.size() > MAX_NAMED_VALUES) {
      throw invalid("preferredLabels has more than " + MAX_NAMED_VALUES + " entries");
    }
    if ("repository".equals(source.type()) && (source.repository() == null || source.repository().isBlank())) {
      throw invalid("source.repository is required for a repository source");
    }
    try {
      // A run of the Pentaho Server comes from that server's repository, which checks its own permissions; the worker
      // gets it from there, never from its own files or a repository of its own.
      if (!ServerRuns.SOURCE.equals(source.type())) {
        sources.check(source, caller);
      }
    } catch (ApiException e) {
      audit.info("{} was refused {} '{}': outside its allowed folders", caller, source.type(),
          source.path().replaceAll("[\\r\\n\\t]", " "));
      throw e;
    }
    return new Checked(p, v, labels, preferred);
  }

  private static Map<String, String> checkNamedValues(String field, Map<String, String> values) {
    if (values == null) {
      return Map.of();
    }
    if (values.size() > MAX_NAMED_VALUES) {
      throw invalid(field + " has more than " + MAX_NAMED_VALUES + " entries");
    }
    for (var e : values.entrySet()) {
      if (e.getKey() == null || !NAME.matcher(e.getKey()).matches()) {
        throw invalid(field + " has an invalid name: '" + e.getKey() + "'");
      }
      if (e.getValue() == null) {
        throw invalid(field + "." + e.getKey() + " has no value");
      }
      if (e.getValue().length() > MAX_VALUE_LENGTH) {
        throw invalid(field + "." + e.getKey() + " is longer than " + MAX_VALUE_LENGTH + " characters");
      }
    }
    return new TreeMap<>(values);
  }

  static ApiException invalid(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "invalid_request", message);
  }
}
