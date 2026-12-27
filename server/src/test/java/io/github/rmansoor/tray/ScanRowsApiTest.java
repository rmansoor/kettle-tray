package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.api.Dtos.JobSource;
import io.github.rmansoor.tray.api.Dtos.JobSubmission;
import io.github.rmansoor.tray.jobs.ActiveScans;
import io.github.rmansoor.tray.jobs.Dispatcher;
import io.github.rmansoor.tray.jobs.JobService;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Data service scans over the rows transport (CWDI-492, design 6.5): an Arrow IPC stream relayed whole message by
 * whole message, an end line after it, errors instead of short results, and scans that take worker slots and count
 * in fair sharing.
 */
@TestPropertySource(properties = {
    "tray.dev-mode=true",
    "tray.runs.log-allow-http=true",
    "tray.rows.max-rows=1000",
    "tray.rows.max-bytes=1000000",
    "tray.rows.max-seconds=60",
    "tray.rows.max-concurrent=10",
    "tray.rows.scan-wait-seconds=1",
    "tray.scans.max-rows=2000",
    "tray.scans.max-bytes=2000000",
    "tray.scans.max-seconds=120",
    "tray.fairness.max-running-per-owner=1",
    "tray.fairness.submit-on-behalf=admin"})
class ScanRowsApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String END_OK = "{\"end\":true,\"rows\":%d,\"truncated\":false,\"stoppedBy\":null,"
      + "\"error\":null,\"pushDown\":{\"state\":\"applied\",\"notes\":[\"worker text that Tray must not relay\"]}}\n";

  @Autowired ActiveScans scans;
  @Autowired PlacementService placement;
  @Autowired JobService jobService;
  @Autowired Dispatcher dispatcher;

  private RunLogStub carte;

  @BeforeEach
  void workerThatOffersRows() throws Exception {
    carte = new RunLogStub();
    carte.binary = call -> arrow(2, 3, END_OK.formatted(6));
    register(registration("w1", "w1", carte.url(), "{}")
        .replace("\"startedAt\":", "\"capabilities\":[\"signed-dispatch\",\"run-log\",\"rows\"],\"startedAt\":"))
        .andExpect(status().isOk());
    beat("w1", heartbeat(1, 1)).andExpect(status().isOk()); // 4 slots, 1 in use
  }

  @AfterEach
  void stop() {
    carte.close();
  }

  /** {@code batches} batches of {@code rows} rows (id, name), the end-of-stream marker, then {@code endLine}. */
  static byte[] arrow(int batches, int rows, String endLine) {
    try (BufferAllocator a = new RootAllocator();
         BigIntVector id = new BigIntVector("id", a);
         VarCharVector name = new VarCharVector("name", a);
         VectorSchemaRoot root = VectorSchemaRoot.of(id, name)) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ArrowStreamWriter w = new ArrowStreamWriter(root, null, out);
      w.start();
      long n = 0;
      for (int b = 0; b < batches; b++) {
        id.allocateNew(rows);
        name.allocateNew(rows);
        for (int i = 0; i < rows; i++) {
          id.set(i, ++n);
          name.setSafe(i, ("row-" + n).getBytes(StandardCharsets.UTF_8));
        }
        root.setRowCount(rows);
        w.writeBatch();
      }
      w.end();
      out.write(endLine.getBytes(StandardCharsets.UTF_8));
      return out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** What a client reads: the rows of the Arrow stream, then Tray's end line. */
  record Read(List<Long> ids, JsonNode end) {}

  static Read read(byte[] body) throws Exception {
    List<Long> ids = new ArrayList<>();
    InputStream in = new ByteArrayInputStream(body);
    try (BufferAllocator a = new RootAllocator(); ArrowStreamReader r = new ArrowStreamReader(in, a)) {
      while (r.loadNextBatch()) {
        BigIntVector id = (BigIntVector) r.getVectorSchemaRoot().getVector("id");
        for (int i = 0; i < r.getVectorSchemaRoot().getRowCount(); i++) {
          ids.add(id.get(i));
        }
      }
      String rest = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
      return new Read(ids, JSON.readTree(rest));
    }
  }

  private static String scanBody(String extra) {
    return "{\"source\":{\"type\":\"file\",\"path\":\"/etl/orders.ktr\"},\"step\":\"service\",\"format\":\"arrow\","
        + "\"parameters\":{\"REGION\":\"eu\"},\"scan\":{\"service\":\"sales.orders\",\"project\":\"sales\","
        + "\"version\":\"1.4\",\"owner\":\"alice\",\"columns\":[{\"name\":\"id\",\"type\":\"BIGINT\"},"
        + "{\"name\":\"name\",\"type\":\"VARCHAR\",\"nullable\":true}],\"pushDown\":{\"step\":\"orders\","
        + "\"filters\":[{\"column\":\"region\",\"op\":\"EQ\",\"values\":[\"eu\"]}]},\"limit\":500}" + extra + "}";
  }

  private ResultActions scan(String token, String body) throws Exception {
    return mvc.perform(post("/api/v1/rows").contentType(MediaType.APPLICATION_JSON).content(body)
        .header("Authorization", "Bearer " + token));
  }

  @Test
  void relaysTheArrowStreamAndEndsWithTraysEndLine() throws Exception {
    MvcResult r = scan(ADMIN_TOKEN, scanBody("")).andExpect(status().isOk()).andReturn();
    assertThat(r.getResponse().getContentType()).isEqualTo("application/vnd.apache.arrow.stream");
    Read read = read(r.getResponse().getContentAsByteArray());
    assertThat(read.ids()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
    ContractValidator.assertMatches("ScanEnd", read.end().toString());
    assertThat(read.end().get("rows").asLong()).isEqualTo(6);
    assertThat(read.end().get("error").isNull()).isTrue();
    assertThat(read.end().get("pushDown").asText()).isEqualTo("applied");
    assertThat(read.end().toString()).doesNotContain("worker text");

    JsonNode ask = JSON.readTree(carte.calls.get(0).body());
    assertThat(ask.get("format").asText()).isEqualTo("arrow");
    assertThat(ask.get("step").asText()).isEqualTo("service");
    assertThat(ask.get("scan").get("service").asText()).isEqualTo("sales.orders");
    assertThat(ask.get("scan").get("version").asText()).isEqualTo("1.4");
    assertThat(ask.get("scan").get("columns").get(0).get("type").asText()).isEqualTo("BIGINT");
    assertThat(ask.get("scan").get("pushDown").get("filters").get(0).get("column").asText()).isEqualTo("region");
    assertThat(ask.get("scan").get("limit").asLong()).isEqualTo(500);
    assertThat(ask.get("scan").has("owner")).as("whom it is for stays in Tray").isFalse();
    assertThat(scans.size()).as("nothing is left behind").isZero();
  }

  /** The story's test: a worker that dies in the middle of a scan gives the client an error, not a short result. */
  @Test
  void aWorkerThatDiesMidScanGivesAnErrorNotAShortResult() throws Exception {
    byte[] whole = arrow(3, 3, END_OK.formatted(9));
    // the schema and the first batch, and half of the second
    byte[] one = arrow(1, 3, "");
    carte.dieAfter = one.length - 8 + (whole.length - one.length) / 3;
    carte.binary = call -> whole;
    Read read = read(scan(ADMIN_TOKEN, scanBody("")).andExpect(status().isOk()).andReturn().getResponse()
        .getContentAsByteArray());
    assertThat(read.ids()).as("only whole batches are relayed").containsExactly(1L, 2L, 3L);
    assertThat(read.end().get("error").asText()).isEqualTo("the worker's answer broke off");
    assertThat(scans.size()).isZero();
  }

  @Test
  void aStreamWithoutTheWorkersEndLineIsAnError() throws Exception {
    carte.binary = call -> arrow(1, 3, "");
    Read read = read(scan(ADMIN_TOKEN, scanBody("")).andExpect(status().isOk()).andReturn().getResponse()
        .getContentAsByteArray());
    assertThat(read.ids()).hasSize(3);
    assertThat(read.end().get("error").asText()).isEqualTo("the worker ended the stream without its end line");
  }

  @Test
  void aFailedPipelineOrAWrongCountIsAnError() throws Exception {
    carte.binary = call -> arrow(1, 3, "{\"end\":true,\"rows\":3,\"error\":\"boom: password=secret\"}\n");
    Read failed = read(scan(ADMIN_TOKEN, scanBody("")).andReturn().getResponse().getContentAsByteArray());
    assertThat(failed.end().get("error").asText()).isEqualTo("the pipeline failed on the worker; its log there says why");
    carte.binary = call -> arrow(1, 3, END_OK.formatted(5));
    Read miscounted = read(scan(ADMIN_TOKEN, scanBody("")).andReturn().getResponse().getContentAsByteArray());
    assertThat(miscounted.end().get("error").asText()).contains("row count");
  }

  @Test
  void reachingALimitIsAnErrorNotTruncation() throws Exception {
    Read rows = read(scan(ADMIN_TOKEN, scanBody(",\"maxRows\":4")).andReturn().getResponse().getContentAsByteArray());
    assertThat(rows.ids()).containsExactly(1L, 2L, 3L);
    assertThat(rows.end().get("stoppedBy").asText()).isEqualTo("maxRows");
    assertThat(rows.end().get("error").asText()).startsWith("the scan reached maxRows (4 rows)");

    carte.binary = call -> arrow(1, 3,
        "{\"end\":true,\"rows\":3,\"truncated\":true,\"stoppedBy\":\"maxSeconds\",\"error\":null}\n");
    Read time = read(scan(ADMIN_TOKEN, scanBody("")).andReturn().getResponse().getContentAsByteArray());
    assertThat(time.end().get("error").asText()).startsWith("the scan reached maxSeconds (120 s)");

    carte.binary = call -> arrow(2, 3, END_OK.formatted(6));
    Read bytes = read(scan(ADMIN_TOKEN, scanBody(",\"maxBytes\":1")).andReturn().getResponse()
        .getContentAsByteArray());
    assertThat(bytes.ids()).isEmpty();
    assertThat(bytes.end().get("stoppedBy").asText()).isEqualTo("maxBytes");
    assertThat(bytes.end().get("error").asText()).startsWith("the scan reached maxBytes");
  }

  @Test
  void aScanIsAnsweredAsArrowOnly() throws Exception {
    scan(ADMIN_TOKEN, scanBody("").replace("\"format\":\"arrow\",", "")).andExpect(status().isBadRequest());
    scan(ADMIN_TOKEN, "{\"source\":{\"type\":\"file\",\"path\":\"/etl/orders.ktr\"},\"step\":\"s\",\"format\":\"arrow\"}")
        .andExpect(status().isBadRequest());
    scan(ADMIN_TOKEN, scanBody("").replace("BIGINT", "LONG")).andExpect(status().isBadRequest());
    scan(ADMIN_TOKEN, scanBody("").replace("\"name\":\"name\"", "\"name\":\"id\""))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("twice")));
    assertThat(carte.calls).isEmpty();
  }

  @Test
  void aWorkerThatIsntArrowGetsA409BeforeAnyRow() throws Exception {
    carte.binary = call -> "{\"fields\":[]}\n".getBytes(StandardCharsets.UTF_8);
    scan(ADMIN_TOKEN, scanBody("")).andExpect(status().isConflict());
  }

  /** Scans take slots, count for their owner, hold batch jobs back while one waits, and leave nothing behind. */
  @Test
  void scansTakeWorkerSlotsAndCountInFairSharing() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    byte[] one = arrow(1, 3, END_OK.formatted(3));
    carte.hold = release;
    carte.holdAfter = one.length / 2;
    carte.binary = call -> one;
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Future<MvcResult>> running = new ArrayList<>();
      for (int i = 0; i < 3; i++) { // the 3 free slots
        running.add(pool.submit(() -> scan(ADMIN_TOKEN, scanBody("")).andReturn()));
      }
      long until = System.currentTimeMillis() + 10_000;
      while (scans.size() < 3 && System.currentTimeMillis() < until) {
        Thread.sleep(20);
      }
      assertThat(scans.size()).isEqualTo(3);
      assertThat(scans.ofOwner("alice")).as("the admin may say whom a scan is for").isEqualTo(3);
      assertThat(scans.ofProject("sales")).isEqualTo(3);
      assertThat(placement.loads().get(0).inFlight()).isEqualTo(3);

      // a batch job of alice's waits: she has scans running and may run 1 thing at once
      String job = jobService.submit(new JobSubmission("trans", new JobSource("file", "/etl/a.ktr", null), "a", null,
          null, null, null, null, null, null, "alice", null), "admin").job().jobId();
      dispatcher.dispatchOnce();
      assertThat(jdbc.sql("SELECT state FROM tray_job WHERE job_id = ?").param(job).query(String.class).single())
          .isEqualTo("QUEUED");
      assertThat(jdbc.sql("SELECT placement FROM tray_job WHERE job_id = ?").param(job).query(String.class)
          .single()).contains("of them data service scans");

      // a fourth scan finds no slot within tray.rows.scan-wait-seconds
      scan(ADMIN_TOKEN, scanBody("")).andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.error").value("no_worker"));

      release.countDown();
      for (Future<MvcResult> f : running) {
        Read r = read(f.get(20, TimeUnit.SECONDS).getResponse().getContentAsByteArray());
        assertThat(r.end().get("error").isNull()).isTrue();
      }
      assertThat(scans.size()).isZero();
      assertThat(placement.loads().get(0).inFlight()).isZero();
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void withoutTheRightToActForOthersAScanIsTheCallers() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    byte[] one = arrow(1, 3, END_OK.formatted(3));
    carte.hold = release;
    carte.holdAfter = one.length / 2;
    carte.binary = call -> one;
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<MvcResult> f = pool.submit(() -> scan(SUBMIT_TOKEN, scanBody("")).andReturn());
      long until = System.currentTimeMillis() + 10_000;
      while (scans.size() < 1 && System.currentTimeMillis() < until) {
        Thread.sleep(20);
      }
      assertThat(scans.ofOwner("alice")).isZero();
      assertThat(scans.ofOwner("submitter")).isEqualTo(1);
      assertThat(scans.ofProject("sales")).isZero();
      release.countDown();
      f.get(20, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void scansHaveTheirOwnLimitsAndPlainReadsKeepTheirs() throws Exception {
    carte.binary = call -> arrow(1, 3, END_OK.formatted(3));
    Read above = read(scan(ADMIN_TOKEN, scanBody(",\"maxRows\":1500,\"maxBytes\":1500000,\"maxSeconds\":90"))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    assertThat(above.ids()).as("a scan may ask for more than a plain read").containsExactly(1L, 2L, 3L);
    JsonNode ask = JSON.readTree(carte.calls.get(carte.calls.size() - 1).body());
    assertThat(ask.get("maxRows").asLong()).isEqualTo(1500);

    Read byDefault = read(scan(ADMIN_TOKEN, scanBody("")).andReturn().getResponse().getContentAsByteArray());
    assertThat(byDefault.ids()).containsExactly(1L, 2L, 3L);
    ask = JSON.readTree(carte.calls.get(carte.calls.size() - 1).body());
    assertThat(ask.get("maxRows").asLong()).as("a scan asking for nothing gets the scan limit").isEqualTo(2000);
    assertThat(ask.get("maxBytes").asLong()).isEqualTo(2000000);
    assertThat(ask.get("maxSeconds").asLong()).isEqualTo(120);

    scan(ADMIN_TOKEN, scanBody(",\"maxRows\":2001")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("maxRows can be at most 2000 here (tray.scans.max-rows)"));
    scan(ADMIN_TOKEN, scanBody(",\"maxBytes\":2000001")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("maxBytes can be at most 2000000 here (tray.scans.max-bytes)"));
    scan(ADMIN_TOKEN, scanBody(",\"maxSeconds\":121")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("maxSeconds can be at most 120 here (tray.scans.max-seconds)"));

    mvc.perform(post("/api/v1/rows").contentType(MediaType.APPLICATION_JSON)
            .content("{\"source\":{\"type\":\"file\",\"path\":\"/etl/orders.ktr\"},\"step\":\"out\",\"maxRows\":1001}")
            .header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("maxRows can be at most 1000 here (tray.rows.max-rows)"));
  }
}
