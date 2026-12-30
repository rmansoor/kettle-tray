package io.github.rmansoor.tray;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Tray: worker registry for Kettle (PDI) Carte workers. */
@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
@EnableScheduling
public class TrayServerApplication {

  public static void main(String[] args) {
    // CWDI-366: "plugins ..." is a client of a running Tray; it never starts one
    if (args.length > 0 && (io.github.rmansoor.tray.plugins.PluginsCli.COMMAND.equals(args[0])
        || io.github.rmansoor.tray.plugins.PluginsCli.STORE.equals(args[0]))) {
      System.exit(io.github.rmansoor.tray.plugins.PluginsCli.main(args));
    }
    SpringApplication.run(TrayServerApplication.class, args);
  }
}
