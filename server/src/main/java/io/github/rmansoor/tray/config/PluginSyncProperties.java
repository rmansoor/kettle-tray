package io.github.rmansoor.tray.config;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * CWDI-366: keeping worker plugins in step with a wanted set per worker label.
 *
 * @param dir where uploaded plugin packages are kept, one file per SHA-256
 * @param maxPackageMb the largest package an admin may upload
 * @param maxUpdatingPerLabel how many workers sharing a wanted set update at once; the others wait their turn, so the
 *     label keeps capacity
 */
@Validated
@ConfigurationProperties("tray.plugins")
public record PluginSyncProperties(
    @DefaultValue("data/plugin-packages") String dir,
    @DefaultValue("200") @Min(1) int maxPackageMb,
    @DefaultValue("1") @Min(1) int maxUpdatingPerLabel) {

  public long maxPackageBytes() {
    return (long) maxPackageMb * 1024 * 1024;
  }
}
