package io.github.rmansoor.tray.plugins;

import io.github.rmansoor.tray.registry.ApiException;
import io.github.rmansoor.tray.registry.RegistryService;
import io.github.rmansoor.tray.registry.WorkerSecrets;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Keeping worker plugins in step (CWDI-366). Admin only, except a worker's download of a package it needs, which
 * takes its registration token and its own secret (SecurityConfig).
 */
@RestController
class PluginsController {

  private static final Logger audit = LoggerFactory.getLogger("io.github.rmansoor.tray.audit");

  /** {@code {"plugins": {"cdc-plugin": "1.3.0"}, "removeOthers": false}} */
  record WantedSetBody(Map<String, String> plugins, Boolean removeOthers) {}

  record Packages(List<PluginPackages.Package> packages) {}

  record WantedSets(List<WantedPlugins.WantedSet> wanted) {}

  record Statuses(List<PluginSync.Status> workers) {}

  private final PluginPackages packages;
  private final WantedPlugins wanted;
  private final PluginSync sync;
  private final RegistryService registry;

  PluginsController(PluginPackages packages, WantedPlugins wanted, PluginSync sync, RegistryService registry) {
    this.packages = packages;
    this.wanted = wanted;
    this.sync = sync;
    this.registry = registry;
  }

  /** The raw .hpk is the body; {@code ?file=} its name. */
  @PostMapping(path = "/api/v1/plugins/packages", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
  ResponseEntity<PluginPackages.Package> upload(@RequestParam("file") String file, HttpServletRequest request,
      Authentication caller) throws IOException {
    PluginPackages.Package p = packages.upload(request.getInputStream(), file, caller.getName());
    return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(p);
  }

  @GetMapping("/api/v1/plugins/packages")
  ResponseEntity<Packages> packages() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Packages(packages.list()));
  }

  @DeleteMapping("/api/v1/plugins/packages/{sha256}")
  ResponseEntity<Void> deletePackage(@PathVariable String sha256, Authentication caller) throws IOException {
    packages.delete(sha256, caller.getName());
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/api/v1/plugins/wanted/{selector}")
  ResponseEntity<WantedPlugins.WantedSet> putWanted(@PathVariable String selector, @RequestBody WantedSetBody body,
      Authentication caller) {
    if (body == null) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "bad_wanted_set", "Send {\"plugins\": {\"id\": \"version\"}}");
    }
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(wanted.put(selector, body.plugins(),
        Boolean.TRUE.equals(body.removeOthers()), caller.getName()));
  }

  @GetMapping("/api/v1/plugins/wanted")
  ResponseEntity<WantedSets> wanted() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new WantedSets(wanted.list()));
  }

  @DeleteMapping("/api/v1/plugins/wanted/{selector}")
  ResponseEntity<Void> deleteWanted(@PathVariable String selector, Authentication caller) {
    wanted.delete(selector, caller.getName());
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/api/v1/plugins/status")
  ResponseEntity<Statuses> status() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Statuses(sync.statuses()));
  }

  /**
   * A worker downloads a package it is to install: only one in its wanted set, while its update needs it (it differs
   * and may go ahead, or is staging). Every download is in the audit log.
   */
  @GetMapping("/api/v1/workers/{id}/plugin-packages/{sha256}")
  ResponseEntity<Resource> download(@PathVariable String id, @PathVariable String sha256,
      @RequestHeader(name = WorkerSecrets.HEADER, required = false) String secret) throws IOException {
    registry.checkWorkerSecret(id, secret);
    if (!sync.mayDownload(id, sha256)) {
      audit.warn("worker={} refused download of plugin package sha256={}: not one its update needs now", id, sha256);
      throw new ApiException(HttpStatus.NOT_FOUND, "unknown_package",
          "This worker has no plugin update that needs the package " + sha256);
    }
    Path file = packages.file(sha256).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "unknown_package",
        "Tray has no plugin package " + sha256));
    PluginPackages.Package p = packages.find(sha256).orElseThrow();
    audit.info("worker={} downloads plugin package {} {} sha256={}", id, p.id(), p.version(), sha256);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_OCTET_STREAM)
        .contentLength(Files.size(file)).header("Content-Disposition", "attachment; filename=\"" + p.fileName() + "\"")
        .body(new FileSystemResource(file));
  }
}
