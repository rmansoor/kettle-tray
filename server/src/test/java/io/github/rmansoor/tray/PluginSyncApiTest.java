package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.rmansoor.tray.jobs.placement.PlacementDecision;
import io.github.rmansoor.tray.jobs.placement.PlacementService;
import io.github.rmansoor.tray.plugins.PluginSync;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** Keeping worker plugins in step with a wanted set per label (CWDI-366). */
@TestPropertySource(properties = {"tray.plugins.max-package-mb=1"})
@ExtendWith(OutputCaptureExtension.class)
class PluginSyncApiTest extends ApiTestSupport {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired PlacementService placement;

  @BeforeEach
  void clean() {
    jdbc.sql("DELETE FROM tray_wanted_set").update();
    jdbc.sql("DELETE FROM tray_plugin_package").update();
  }

  /** A package as the package format writes it: helix-plugin.json and a part. */
  static byte[] hpk(String id, String version, String kind) throws Exception {
    return zip(Map.of("helix-plugin.json", ("{\"manifestVersion\":1,\"id\":\"" + id + "\",\"name\":\"" + id
        + "\",\"version\":\"" + version + "\",\"vendor\":\"Test\",\"kind\":\"" + kind + "\",\"license\":\"none\"}")
        .getBytes(StandardCharsets.UTF_8), "pdi/" + id + ".jar", ("jar of " + id + " " + version).getBytes(StandardCharsets.UTF_8)));
  }

  static byte[] zip(Map<String, byte[]> entries) throws Exception {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    try (ZipOutputStream z = new ZipOutputStream(b)) {
      for (Map.Entry<String, byte[]> e : entries.entrySet()) {
        z.putNextEntry(new ZipEntry(e.getKey()));
        z.write(e.getValue());
        z.closeEntry();
      }
    }
    return b.toByteArray();
  }

  static String sha(byte[] b) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
  }

  private ResultActions upload(String file, byte[] body, String token) throws Exception {
    return mvc.perform(post("/api/v1/plugins/packages").param("file", file).header("Authorization", "Bearer " + token)
        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(body));
  }

  private ResultActions upload(String file, byte[] body) throws Exception {
    return upload(file, body, ADMIN_TOKEN);
  }

  private ResultActions wanted(String selector, String body) throws Exception {
    return mvc.perform(put("/api/v1/plugins/wanted/{s}", selector).header("Authorization", "Bearer " + ADMIN_TOKEN)
        .contentType(MediaType.APPLICATION_JSON).content(body));
  }

  /** A worker that can update its plugins (or not), with the Plugin Manager plugins it reports. */
  private void worker(String id, String labels, boolean canSync, String startedAt, String... plugins) throws Exception {
    StringBuilder p = new StringBuilder("[");
    for (int i = 0; i < plugins.length; i += 2) {
      p.append(i == 0 ? "" : ",").append("{\"id\":\"").append(plugins[i]).append("\",\"version\":\"").append(plugins[i + 1])
          .append("\",\"source\":\"plugin-manager\"}");
    }
    p.append("]");
    String body = registration(id, id, "https://" + id + ".internal:8081", labels)
        .replace("\"startedAt\":\"2026-12-08T09:59:50Z\"", "\"capabilities\":" + (canSync ? "[\"signed-dispatch\",\"plugin-sync\"]" : "[\"signed-dispatch\"]")
            + ",\"plugins\":" + p + ",\"startedAt\":\"" + startedAt + "\"");
    register(body).andExpect(status().isOk());
  }

  private long seq = 1;

  /** A heartbeat, optionally with a pluginSync report; answers the ack. */
  private JsonNode syncBeat(String id, String report) throws Exception {
    String hb = heartbeat(seq++, 0);
    if (report != null) {
      hb = hb.substring(0, hb.lastIndexOf('}')) + ",\"pluginSync\":" + report + "}";
    }
    return JSON.readTree(body(beat(id, hb).andExpect(status().isOk())));
  }

  private JsonNode syncStatus(String id) throws Exception {
    for (JsonNode w : JSON.readTree(body(adminGet("/api/v1/plugins/status").andExpect(status().isOk()))).path("workers")) {
      if (w.path("workerId").asText().equals(id)) {
        return w;
      }
    }
    return null;
  }

  private ResultActions download(String worker, String sha, String secret) throws Exception {
    var r = get("/api/v1/workers/{id}/plugin-packages/{sha}", worker, sha).header("Authorization", "Bearer " + WORKER_TOKEN);
    if (secret != null) {
      r.header(WorkerSecrets.HEADER, secret);
    }
    return mvc.perform(r);
  }

  @Test
  void packagesAreCheckedFromTheirManifestWithoutExtractingAnything() throws Exception {
    byte[] cdc = hpk("cdc-plugin", "1.3.0", "pdi");
    ResultActions r = upload("cdc-plugin-1.3.0.hpk", cdc).andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("cdc-plugin")).andExpect(jsonPath("$.version").value("1.3.0"))
        .andExpect(jsonPath("$.sha256").value(sha(cdc)));
    ContractValidator.assertMatchesResponse("/plugins/packages", "post", 201, body(r));
    upload("cdc-plugin-1.3.0.hpk", cdc).andExpect(status().isCreated()); // the same file again
    upload("cdc-plugin-1.3.0.hpk", hpk("cdc-plugin", "1.3.0", "both")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.error").value("package_exists"));
    upload("cdc.hpk", cdc).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("bad_package_name"));
    upload("cdc-plugin-1.4.0.hpk", cdc).andExpect(status().is(422))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("not what its name says")));
    upload("studio-1.0.0.hpk", hpk("studio", "1.0.0", "server")).andExpect(status().is(422))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("kind server")));
    upload("junk-1.0.0.hpk", "not a zip at all".getBytes(StandardCharsets.UTF_8)).andExpect(status().is(422))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("readable zip")));
    byte[] bigManifest = zip(Map.of("helix-plugin.json", new byte[70 * 1024]));
    upload("big-1.0.0.hpk", bigManifest).andExpect(status().is(422))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("larger than 64 KB")));
    Map<String, byte[]> many = new java.util.HashMap<>();
    for (int i = 0; i <= 10_000; i++) {
      many.put("f" + i, new byte[0]);
    }
    upload("many-1.0.0.hpk", zip(many)).andExpect(status().is(422))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("entries")));
    byte[] tooBig = new byte[1024 * 1024 + 10];
    upload("huge-1.0.0.hpk", tooBig).andExpect(status().is(413));
    upload("cdc-plugin-1.3.1.hpk", hpk("cdc-plugin", "1.3.1", "pdi"), SUBMIT_TOKEN).andExpect(status().isForbidden());
    upload("cdc-plugin-1.3.1.hpk", hpk("cdc-plugin", "1.3.1", "pdi"), WORKER_TOKEN).andExpect(status().isForbidden());
    adminGet("/api/v1/plugins/packages").andExpect(jsonPath("$.packages.length()").value(1));
  }

  @Test
  void aWantedSetTakesOnlyUploadedExactVersions() throws Exception {
    wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().is(422))
        .andExpect(jsonPath("$.error").value("package_missing"));
    upload("cdc-plugin-1.3.0.hpk", hpk("cdc-plugin", "1.3.0", "pdi")).andExpect(status().isCreated());
    wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.x\"}}").andExpect(status().isBadRequest());
    wanted("not a label", "{\"plugins\":{}}").andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error").value("bad_selector"));
    ResultActions r = wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());
    ContractValidator.assertMatchesResponse("/plugins/wanted/{selector}", "put", 200, body(r));
    adminGet("/api/v1/plugins/wanted").andExpect(jsonPath("$.wanted[0].selector").value("region=eu-west"))
        .andExpect(jsonPath("$.wanted[0].plugins.cdc-plugin").value("1.3.0"));
    String sha = sha(hpk("cdc-plugin", "1.3.0", "pdi"));
    mvc.perform(delete("/api/v1/plugins/packages/{s}", sha).header("Authorization", "Bearer " + ADMIN_TOKEN))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("package_in_use"));
  }

  @Test
  void aWorkerThatDiffersIsToldDownloadsUpdatesAndIsInStepAfterItsRestart(CapturedOutput out) throws Exception {
    byte[] pkg = hpk("cdc-plugin", "1.3.0", "pdi");
    String sha = sha(pkg);
    upload("cdc-plugin-1.3.0.hpk", pkg).andExpect(status().isCreated());
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    assertThat(syncStatus("w1")).as("no wanted set: not shown").isNull();
    wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());

    JsonNode s = syncStatus("w1");
    assertThat(s.path("state").asText()).isEqualTo("differs");
    assertThat(s.path("changes").get(0).path("kind").asText()).isEqualTo("change");
    assertThat(s.path("changes").get(0).path("from").asText()).isEqualTo("1.2.0");
    ContractValidator.assertMatchesResponse("/plugins/status", "get", 200,
        body(adminGet("/api/v1/plugins/status")));

    JsonNode ack = syncBeat("w1", null);
    JsonNode plugins = ack.path("plugins");
    assertThat(plugins.path("wanted").get(0).path("sha256").asText()).isEqualTo(sha);
    String wantedId = plugins.path("wantedId").asText();
    String url = plugins.path("wanted").get(0).path("download").asText();
    assertThat(url).isEqualTo("/api/v1/workers/w1/plugin-packages/" + sha);

    download("w1", sha, null).andExpect(status().is4xxClientError());
    download("w1", sha, "wrong-secret-0123456789").andExpect(status().is4xxClientError());
    byte[] got = download("w1", sha, secrets.get("w1")).andExpect(status().isOk()).andReturn().getResponse()
        .getContentAsByteArray();
    assertThat(got).isEqualTo(pkg);
    assertThat(out.getOut()).contains("worker=w1 downloads plugin package cdc-plugin 1.3.0 sha256=" + sha);
    download("w1", "0".repeat(64), secrets.get("w1")).andExpect(status().isNotFound());

    // staging: no new jobs, and dispatch says why
    syncBeat("w1", "{\"wantedId\":\"" + wantedId + "\",\"state\":\"staging\"}");
    assertThat(syncStatus("w1").path("state").asText()).isEqualTo("staging");
    PlacementDecision d = placement.place(Map.of(), Set.of());
    assertThat(d.placed()).isFalse();
    assertThat(d.candidates().get(0).excludedBecause()).isEqualTo(PluginSync.UPDATING);

    syncBeat("w1", "{\"wantedId\":\"" + wantedId + "\",\"state\":\"waiting_for_runs\",\"waitingRuns\":2}");
    s = syncStatus("w1");
    assertThat(s.path("state").asText()).isEqualTo("waiting_for_runs");
    assertThat(s.path("waitingRuns").asInt()).isEqualTo(2);
    assertThat(out.getOut()).contains("worker=w1 plugin update waiting_for_runs");

    // restarting: the package isn't needed any more, so it can't be downloaded
    syncBeat("w1", "{\"wantedId\":\"" + wantedId + "\",\"state\":\"restarting\"}");
    download("w1", sha, secrets.get("w1")).andExpect(status().isNotFound());
    assertThat(placement.place(Map.of(), Set.of()).placed()).isFalse();

    // the new process registers with the wanted plugins
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T10:05:00Z", "cdc-plugin", "1.3.0");
    assertThat(syncStatus("w1").path("state").asText()).isEqualTo("in_step");
    assertThat(syncBeat("w1", null).has("plugins")).isFalse();
    assertThat(placement.place(Map.of(), Set.of()).placed()).as("back to taking jobs").isTrue();
  }

  @Test
  void oneWorkerPerLabelAtATimeTheOthersAreQueued() throws Exception {
    upload("cdc-plugin-1.3.0.hpk", hpk("cdc-plugin", "1.3.0", "pdi")).andExpect(status().isCreated());
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    worker("w2", "{\"region\":\"eu-west\"}", true, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());
    assertThat(syncStatus("w1").path("state").asText()).isEqualTo("differs");
    assertThat(syncStatus("w2").path("state").asText()).isEqualTo("queued");
    assertThat(syncBeat("w2", null).has("plugins")).as("a queued worker isn't told yet").isFalse();
    String sha = sha(hpk("cdc-plugin", "1.3.0", "pdi"));
    download("w2", sha, secrets.get("w2")).andExpect(status().isNotFound());
    // w1 is done: w2's turn
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T10:05:00Z", "cdc-plugin", "1.3.0");
    assertThat(syncStatus("w2").path("state").asText()).isEqualTo("differs");
    assertThat(syncBeat("w2", null).has("plugins")).isTrue();
  }

  @Test
  void aFailedUpdateIsNotTriedAgainUntilTheWantedSetChanges() throws Exception {
    upload("cdc-plugin-1.3.0.hpk", hpk("cdc-plugin", "1.3.0", "pdi")).andExpect(status().isCreated());
    upload("cdc-plugin-1.3.1.hpk", hpk("cdc-plugin", "1.3.1", "pdi")).andExpect(status().isCreated());
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());
    String wantedId = syncBeat("w1", null).path("plugins").path("wantedId").asText();
    syncBeat("w1", "{\"wantedId\":\"" + wantedId + "\",\"state\":\"failed\",\"message\":\"refused: SIGNATURE\"}");
    JsonNode s = syncStatus("w1");
    assertThat(s.path("state").asText()).isEqualTo("failed");
    assertThat(s.path("message").asText()).isEqualTo("refused: SIGNATURE");
    assertThat(syncBeat("w1", null).has("plugins")).isFalse();
    assertThat(placement.place(Map.of(), Set.of()).placed()).as("a failed worker takes jobs").isTrue();
    // an old report about another wanted set is dropped
    syncBeat("w1", "{\"wantedId\":\"0000000000000000\",\"state\":\"staging\"}");
    assertThat(syncStatus("w1").path("state").asText()).isEqualTo("failed");
    wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.3.1\"}}").andExpect(status().isOk());
    assertThat(syncStatus("w1").path("state").asText()).isEqualTo("differs");
    assertThat(syncBeat("w1", null).path("plugins").path("wanted").get(0).path("version").asText()).isEqualTo("1.3.1");
  }

  @Test
  void aRestartThatDidntBringTheWantedPluginsIsAFailure() throws Exception {
    upload("cdc-plugin-1.3.0.hpk", hpk("cdc-plugin", "1.3.0", "pdi")).andExpect(status().isCreated());
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    wanted("*", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());
    String wantedId = syncBeat("w1", null).path("plugins").path("wantedId").asText();
    syncBeat("w1", "{\"wantedId\":\"" + wantedId + "\",\"state\":\"restarting\"}");
    clock.set(T0.plusSeconds(60));
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T10:05:00Z", "cdc-plugin", "1.2.0");
    JsonNode s = syncStatus("w1");
    assertThat(s.path("state").asText()).isEqualTo("failed");
    assertThat(s.path("message").asText()).contains("came back with the old ones");
    // no loop: it isn't told again, it isn't left out of dispatch, and that holds through more heartbeats
    for (int i = 0; i < 3; i++) {
      assertThat(syncBeat("w1", null).has("plugins")).isFalse();
    }
    assertThat(syncStatus("w1").path("state").asText()).isEqualTo("failed");
    assertThat(placement.place(Map.of(), Set.of()).placed()).isTrue();
    download("w1", sha(hpk("cdc-plugin", "1.3.0", "pdi")), secrets.get("w1")).andExpect(status().isNotFound());
  }

  @Test
  void aWorkerThatRestartedForAnotherReasonWhileUpdatingStartsOver() throws Exception {
    upload("cdc-plugin-1.3.0.hpk", hpk("cdc-plugin", "1.3.0", "pdi")).andExpect(status().isCreated());
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    wanted("*", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());
    String wantedId = syncBeat("w1", null).path("plugins").path("wantedId").asText();
    syncBeat("w1", "{\"wantedId\":\"" + wantedId + "\",\"state\":\"waiting_for_runs\",\"waitingRuns\":1}");
    assertThat(placement.place(Map.of(), Set.of()).placed()).isFalse();
    // it crashed and came back, still with 1.2.0: not stuck waiting for runs, and not a failed update
    clock.set(T0.plusSeconds(60));
    worker("w1", "{\"region\":\"eu-west\"}", true, "2026-12-08T10:05:00Z", "cdc-plugin", "1.2.0");
    assertThat(syncStatus("w1").path("state").asText()).isEqualTo("differs");
    assertThat(syncBeat("w1", null).path("plugins").path("wantedId").asText()).isEqualTo(wantedId);
    assertThat(placement.place(Map.of(), Set.of()).placed()).as("it takes jobs until it starts again").isTrue();
  }

  @Test
  void conflictingWantedSetsAndOlderWorkersChangeNothing() throws Exception {
    upload("cdc-plugin-1.3.0.hpk", hpk("cdc-plugin", "1.3.0", "pdi")).andExpect(status().isCreated());
    upload("cdc-plugin-1.4.0.hpk", hpk("cdc-plugin", "1.4.0", "pdi")).andExpect(status().isCreated());
    worker("w1", "{\"region\":\"eu-west\",\"tier\":\"gold\"}", true, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    worker("w2", "{\"region\":\"us-east\"}", false, "2026-12-08T09:59:50Z", "cdc-plugin", "1.2.0");
    wanted("region=eu-west", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());
    wanted("tier=gold", "{\"plugins\":{\"cdc-plugin\":\"1.4.0\"}}").andExpect(status().isOk());
    wanted("region=us-east", "{\"plugins\":{\"cdc-plugin\":\"1.3.0\"}}").andExpect(status().isOk());
    JsonNode s = syncStatus("w1");
    assertThat(s.path("state").asText()).isEqualTo("conflict");
    assertThat(s.path("message").asText()).contains("1.3.0 (region=eu-west)").contains("1.4.0 (tier=gold)");
    assertThat(syncBeat("w1", null).has("plugins")).isFalse();
    assertThat(syncStatus("w2").path("state").asText()).isEqualTo("not_supported");
    assertThat(syncBeat("w2", null).has("plugins")).isFalse();
  }
}
