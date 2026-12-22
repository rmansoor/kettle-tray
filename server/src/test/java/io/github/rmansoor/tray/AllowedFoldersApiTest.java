package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** Allowed folders (CWDI-371) on: jobs and rows are held to the same folders, per caller. */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.sources.allowed.admin=any",
    "tray.sources.allowed.submitter=file:/etl/finance,repository:prod:/public/finance",
    "tray.sources.allowed.default=file:/etl/shared"})
@ExtendWith(OutputCaptureExtension.class)
class AllowedFoldersApiTest extends ApiTestSupport {

  private static final String END = "{\"end\":true,\"rows\":0,\"truncated\":false,\"stoppedBy\":null,\"error\":null}";
  private RunLogStub carte;

  @BeforeEach
  void workerThatOffersRows() throws Exception {
    carte = new RunLogStub();
    carte.answer = "{\"fields\":[]}\n" + END + "\n";
    register(registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":[\"signed-dispatch\",\"rows\"],\"startedAt\":"))
        .andExpect(status().isOk());
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk());
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  private ResultActions call(String path, String token, String body) throws Exception {
    return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body)
        .header("Authorization", "Bearer " + token));
  }

  private static String source(String type, String path, String repository) {
    return "\"source\":{\"type\":\"" + type + "\",\"path\":\"" + path + "\""
        + (repository == null ? "" : ",\"repository\":\"" + repository + "\"") + "}";
  }

  /** The job and the rows request for one source get the same answer. */
  private void both(String token, String source, int expected) throws Exception {
    ResultActions job = call("/api/v1/jobs", token, "{\"kind\":\"trans\"," + source + "}");
    ResultActions rows = call("/api/v1/rows", token, "{\"step\":\"out\"," + source + "}");
    if (expected == 403) {
      job.andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("source_not_allowed"));
      rows.andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("source_not_allowed"));
    } else {
      job.andExpect(status().isCreated());
      rows.andExpect(status().isOk());
    }
  }

  @Test
  void jobsAndRowsAreHeldToTheSameFolders(CapturedOutput out) throws Exception {
    both(SUBMIT_TOKEN, source("file", "/etl/finance/load.ktr", null), 200);
    both(SUBMIT_TOKEN, source("repository", "/public/finance/close", "prod"), 200);
    int asked = carte.calls.size();

    both(SUBMIT_TOKEN, source("file", "/etl/hr/pay.ktr", null), 403);
    both(SUBMIT_TOKEN, source("file", "/etl/finance/../hr/pay.ktr", null), 403);
    both(SUBMIT_TOKEN, source("repository", "/public/finance/close", "test"), 403);
    assertThat(carte.calls).as("no refused read reached the worker").hasSize(asked);

    assertThat(out.getAll()).contains("submitter was refused file '/etl/hr/pay.ktr': outside its allowed folders");
  }

  @Test
  void namedTokensWithoutAnEntryGetTheDefaultAndTheAdminIsUnlimited() throws Exception {
    both("test-pipelines-token-0001", source("file", "/etl/shared/x.ktr", null), 200);
    both("test-pipelines-token-0001", source("file", "/etl/finance/load.ktr", null), 403);
    both(ADMIN_TOKEN, source("file", "/anywhere/x.ktr", null), 200);
  }
}
